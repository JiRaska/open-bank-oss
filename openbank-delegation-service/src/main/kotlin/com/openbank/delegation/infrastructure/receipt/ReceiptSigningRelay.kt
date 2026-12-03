// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.DelegationOutboxRepository
import com.openbank.delegation.application.port.out.ReceiptSigner
import com.openbank.delegation.domain.event.PaymentProposalReceiptSigned
import com.openbank.delegation.domain.model.ApprovalReceiptStatement
import com.openbank.delegation.domain.model.ApprovalReceipts
import com.openbank.delegation.domain.model.Jcs
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.AbstractClaimFencedOutboxRepository
import com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher
import com.openbank.libs.persistence.outbox.AbstractOutboxOldestAgeGauge
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.persistence.outbox.OutboxRepository
import com.openbank.libs.persistence.outbox.OutboxRepositoryV2
import com.openbank.libs.persistence.outbox.OutboxTableShape
import com.openbank.libs.persistence.outbox.PanacheClaimFencedOutboxEntityV2
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.core.Vertx
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Typed
import jakarta.persistence.Entity
import jakarta.persistence.Table
import kotlinx.coroutines.future.await
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.faulttolerance.Bulkhead
import org.eclipse.microprofile.faulttolerance.Timeout
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/*
 * ADR-0401 D3/D4: approval receipts are signed AFTER the approval commits, by a relay on the fleet
 * outbox kernel (ADR-0050 / ADR-0327). One signing-outbox row per receipt; the kernel claims and
 * backs off PER ROW, so one row that keeps failing never holds back the others. Attempts are not
 * bounded — a receipt is evidence and is never dropped — and a row that keeps failing is named on
 * `openbank_delegation_receipt_stuck{reason}` instead of disappearing into an age.
 */

internal const val RECEIPT_SERVICE = "delegation-receipt"
internal const val SIGN_RECEIPT = "sign-approval-receipt"

@Entity
@Table(name = "delegation_receipt_signing_outbox")
class ReceiptSigningOutboxEntity : PanacheClaimFencedOutboxEntityV2()

@ApplicationScoped
class ReceiptSigningRepository :
    AbstractClaimFencedOutboxRepository<ReceiptSigningOutboxEntity>(
        OutboxTableShape("delegation_receipt_signing_outbox"),
        ReceiptSigningOutboxEntity::class.java,
    ) {
    // Evidence is never dead-lettered: retry with backoff until signed; the stuck gauge names it.
    override val maxAttempts: Int get() = Int.MAX_VALUE
}

/** Writes the PENDING receipt and its signing row, inside the approval's own transaction. */
@ApplicationScoped
class ApprovalReceiptWriter {
    fun enqueue(session: Mutiny.Session, statement: ApprovalReceiptStatement, synthetic: Boolean): Uni<Void> =
        session.createNativeQuery<Any>(INSERT_RECEIPT_SQL)
            .setParameter("proposal", statement.proposalId)
            .setParameter("receipt", statement.receiptId)
            .setParameter("hash", statement.payloadSha256)
            .setParameter("client", statement.mcpClientId)
            .setParameter("grant", statement.grantId)
            .setParameter("approvedAt", statement.approvedAt.atOffset(ZoneOffset.UTC))
            .setParameter("producer", statement.auditProducer)
            .setParameter("seq", statement.auditSeq)
            .setParameter("auditHash", statement.auditHash)
            .executeUpdate()
            .flatMap { inserted ->
                check(inserted == 1) { "approval receipt not persisted" }
                session.createNativeQuery<Any>(INSERT_SIGNING_ROW_SQL)
                    .setParameter("eventId", Ids.newId())
                    .setParameter("proposal", statement.proposalId)
                    .setParameter("type", SIGN_RECEIPT)
                    .setParameter("payload", statement.proposalId.toString())
                    .setParameter("synthetic", synthetic)
                    .executeUpdate()
            }
            .replaceWithVoid()

    private companion object {
        const val INSERT_RECEIPT_SQL = """
            INSERT INTO delegation_approval_receipts (proposal_id, receipt_id, payload_sha256, mcp_client_id,
                grant_id, approved_at, audit_producer, audit_seq, audit_hash)
            VALUES (:proposal, :receipt, :hash, :client, :grant, :approvedAt, :producer, :seq, :auditHash)
        """
        const val INSERT_SIGNING_ROW_SQL = """
            INSERT INTO delegation_receipt_signing_outbox (event_id, aggregate_id, event_type, payload, synthetic)
            VALUES (:eventId, :proposal, :type, :payload, :synthetic)
        """
    }
}

/**
 * The relay's "publisher": signs one receipt. Idempotent — an already SIGNED row is a no-op, so
 * a redelivered claim never signs twice. The blocking signer call runs off the event loop and the
 * write resumes on the Vert.x context; the SIGNED update and its lifecycle event commit together.
 */
@ApplicationScoped
// Typed to itself: the lifecycle dispatcher injects OutboxEventPublisher by interface.
@Typed(ReceiptSigningPublisher::class)
class ReceiptSigningPublisher(
    private val signer: ReceiptSigner,
    private val lifecycle: DelegationOutboxRepository,
    private val mapper: ObjectMapper,
) : OutboxEventPublisher {
    override suspend fun publish(entry: OutboxEntry) {
        val proposalId = UUID.fromString(entry.payload)
        val pending = Panache.withSession {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Array<Any?>>(LOAD_PENDING_SQL).setParameter("proposal", proposalId).resultList
            }
        }.awaitSuspending().singleOrNull() ?: return // already SIGNED: nothing to do
        val statement = toStatement(proposalId, pending)
        val kid = signer.kid
        val body = statement.body(kid)
        val der = offEventLoop { signer.signDer(ApprovalReceipts.signingInput(body)) }
        val signature = ApprovalReceipts.derToJose(der)
        val now = Instant.now()
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(MARK_SIGNED_SQL)
                    .setParameter("kid", kid)
                    // The exact signed bytes (JCS, signature excluded), so a reader can re-verify them.
                    .setParameter("body", Jcs.canonicalize(body))
                    .setParameter("signature", signature)
                    .setParameter("signedAt", now.atOffset(ZoneOffset.UTC))
                    .setParameter("proposal", proposalId)
                    .executeUpdate()
                    .flatMap { updated ->
                        if (updated == 0) {
                            Uni.createFrom().voidItem() // a concurrent claim signed it first
                        } else {
                            lifecycle.persistInTransaction(signedEvent(statement, kid, now, entry.synthetic))
                        }
                    }
            }
        }.awaitSuspending()
    }

    private fun signedEvent(statement: ApprovalReceiptStatement, kid: String, at: Instant, synthetic: Boolean) =
        PaymentProposalReceiptSigned(
            aggregateId = statement.proposalId,
            receiptId = statement.receiptId,
            kid = kid,
            auditSeq = statement.auditSeq,
            occurredAt = at,
        ).let {
            OutboxMessage(
                aggregateId = it.aggregateId,
                eventType = it.eventType,
                payload = mapper.writeValueAsString(it),
                createdAt = at,
                synthetic = synthetic,
            )
        }

    private suspend fun <T> offEventLoop(block: () -> T): T {
        val context = Vertx.currentContext() ?: return block()
        return context.executeBlocking(Callable { block() }, false).toCompletionStage().await()
    }

    @Suppress("MagicNumber") // column positions of LOAD_PENDING_SQL
    private fun toStatement(proposalId: UUID, row: Array<Any?>) = ApprovalReceiptStatement(
        receiptId = row[0] as UUID,
        proposalId = proposalId,
        payloadSha256 = row[1].toString().trim(),
        mcpClientId = row[2] as String,
        grantId = row[3] as UUID,
        approvedAt = toInstant(row[4]),
        auditProducer = row[5] as String,
        auditSeq = (row[6] as Number).toLong(),
        auditHash = row[7].toString().trim(),
    )

    private fun toInstant(value: Any?): Instant = when (value) {
        is OffsetDateTime -> value.toInstant()
        is Instant -> value
        is java.time.LocalDateTime -> value.toInstant(ZoneOffset.UTC)
        is java.sql.Timestamp -> value.toInstant()
        else -> error("unexpected approved_at type ${value?.javaClass}")
    }

    private companion object {
        const val LOAD_PENDING_SQL = """
            SELECT receipt_id, payload_sha256, mcp_client_id, grant_id, approved_at, audit_producer,
                   audit_seq, audit_hash
            FROM delegation_approval_receipts WHERE proposal_id = :proposal AND status = 'PENDING'
        """
        const val MARK_SIGNED_SQL = """
            UPDATE delegation_approval_receipts
            SET status = 'SIGNED', kid = :kid, signed_body = :body, signature = :signature, signed_at = :signedAt
            WHERE proposal_id = :proposal AND status = 'PENDING'
        """
    }
}

@Startup
@ApplicationScoped
class ReceiptSigningOutboxAge(private val repo: ReceiptSigningRepository, metrics: DomainMetrics) :
    AbstractOutboxOldestAgeGauge(metrics) {
    override val service: String get() = RECEIPT_SERVICE
    override val repository: OutboxRepositoryV2 get() = repo

    @PostConstruct
    fun register() = registerOldestAgeGauge()

    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-receipt-outbox-age",
    )
    suspend fun refresh() = refreshOldestAge()
}

/**
 * `openbank_delegation_receipt_stuck{reason}`: unsigned receipts that have failed at least
 * [STUCK_AFTER] times, by a closed reason set read from the error prefix the signer writes.
 * Registered at boot (not first use) so an absent series is never mistaken for zero.
 */
@Startup
@ApplicationScoped
class ReceiptStuckGauge(private val registry: MeterRegistry) {
    private val values = ConcurrentHashMap<String, AtomicLong>()

    @PostConstruct
    fun register() {
        REASONS.forEach { reason ->
            val cell = values.computeIfAbsent(reason) { AtomicLong() }
            Gauge.builder(METRIC, cell) { it.get().toDouble() }.tag("reason", reason).register(registry)
        }
    }

    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-receipt-stuck",
    )
    suspend fun refresh() {
        val rows = Panache.withSession {
            Panache.getSession().flatMap { s -> s.createNativeQuery<Array<Any?>>(STUCK_SQL).resultList }
        }.awaitSuspending()
        val counts = rows.associate { (it[0] as String) to (it[1] as Number).toLong() }
        REASONS.forEach { values.getValue(it).set(counts[it] ?: 0L) }
    }

    companion object {
        const val METRIC = "openbank.delegation.receipt.stuck"
        const val STUCK_AFTER = 5
        val REASONS = listOf("signer_unavailable", "signer_unconfigured", "canonicalisation_error", "other")
        private const val STUCK_SQL = """
            SELECT CASE
                     WHEN last_error LIKE '%signer_unconfigured%' THEN 'signer_unconfigured'
                     WHEN last_error LIKE '%signer_unavailable%' THEN 'signer_unavailable'
                     WHEN last_error LIKE '%JCS%' THEN 'canonicalisation_error'
                     ELSE 'other'
                   END AS reason, count(*)
            FROM delegation_receipt_signing_outbox
            WHERE status <> 'SENT' AND attempt_count >= $STUCK_AFTER
            GROUP BY 1
        """
    }
}

@ApplicationScoped
class ReceiptSigningDispatcher(
    private val repository: ReceiptSigningRepository,
    private val publisher: ReceiptSigningPublisher,
    @ConfigProperty(name = "openbank.outbox.dispatch-enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.outbox.poll-interval", defaultValue = "1s")
    override val dispatchPollInterval: Duration,
    metrics: DomainMetrics,
) : AbstractOutboxDispatcher(metrics) {
    override val service: String get() = RECEIPT_SERVICE
    override val outboxRepository: OutboxRepository get() = repository
    override val outboxEventPublisher: OutboxEventPublisher get() = publisher

    @Scheduled(
        every = "\${openbank.outbox.poll-interval:1s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-receipt-signer",
    )
    @Bulkhead(1)
    @Timeout(BATCH_TIMEOUT_MS)
    suspend fun dispatch() {
        if (enabled) dispatchScheduledBatch()
    }

    // No @Retry/@CircuitBreaker around one receipt: the kernel's per-row backoff IS the retry, and
    // a breaker opened by one bad row would stall every other receipt — the exact stall D3 forbids.
    @Timeout(SIGN_TIMEOUT_MS)
    override suspend fun publishWithResilience(entry: OutboxEntry) = publisher.publish(entry)

    private companion object {
        const val BATCH_TIMEOUT_MS = 30_000L
        const val SIGN_TIMEOUT_MS = 5_000L
    }
}
