// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.DelegationOutboxRepository
import com.openbank.delegation.application.port.out.ReceiptSigner
import com.openbank.delegation.domain.event.PaymentProposalReceiptSigned
import com.openbank.delegation.domain.model.ApprovalReceiptStatement
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.core.Vertx
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hibernate.reactive.mutiny.Mutiny
import org.jboss.logging.Logger
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/*
 * ADR-0401 D3/D4: approval receipts are signed AFTER the approval commits. The receipts table is
 * its own work queue — no outbox table, so no outbox dispatcher cutover. A scheduled signer
 * leases a batch of due PENDING rows (FOR UPDATE SKIP LOCKED, so replicas never take the same
 * row), then signs and records EACH row independently: one failing row backs off on its own and
 * never holds back the others. Attempts are unbounded — a receipt is evidence and is never dropped
 * — and a row that keeps failing is named on `openbank_delegation_receipt_stuck{reason}`.
 */

/** Writes the PENDING receipt inside the approval's own transaction. */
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
            .setParameter("synthetic", synthetic)
            .executeUpdate()
            .map { inserted -> check(inserted == 1) { "approval receipt not persisted" } }
            .replaceWithVoid()

    private companion object {
        const val INSERT_RECEIPT_SQL = """
            INSERT INTO delegation_approval_receipts (proposal_id, receipt_id, payload_sha256, mcp_client_id,
                grant_id, approved_at, audit_producer, audit_seq, audit_hash, synthetic)
            VALUES (:proposal, :receipt, :hash, :client, :grant, :approvedAt, :producer, :seq, :auditHash,
                :synthetic)
        """
    }
}

/**
 * Signs a PENDING receipt owned by the caller's lease. An expired claim can require another KMS
 * attempt, but only the current owner can commit the signature and its lifecycle event together.
 * The blocking signer call runs off the event loop.
 */
// Resolve the selected signer at startup so managed-key validation runs before the first poll.
@Startup
@ApplicationScoped
class ReceiptSigningService(
    private val signer: ReceiptSigner,
    private val lifecycle: DelegationOutboxRepository,
    private val mapper: ObjectMapper,
    // ADR-0403 D3 step 2: v1 (ES256) until the operator flips openbank.delegation.receipt.format=v2.
    private val format: ReceiptFormat,
) {
    /** True when this call signed the receipt, false when there was nothing PENDING to sign. */
    suspend fun sign(proposalId: UUID, leaseOwner: UUID? = null): Boolean {
        val pending = Panache.withSession {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Array<Any?>>(LOAD_PENDING_SQL)
                    .setParameter("proposal", proposalId)
                    .setParameter("owner", leaseOwner)
                    .resultList
            }
        }.awaitSuspending().singleOrNull() ?: return false
        val statement = toStatement(proposalId, pending)
        val synthetic = pending[SYNTHETIC_COLUMN] == true
        // Every signer call can block on the managed keys (the kids and public keys are fetched from
        // them once, lazily), so the whole envelope is built off the event loop. A signature the
        // published key would not verify is never returned: the row stays PENDING under its own
        // stuck reason instead (signature_mismatch).
        val signed = offEventLoop { ReceiptEnvelopes.sign(statement, signer, format.mlDsa) }
        val kid = signed.kid
        val now = Instant.now()
        return Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(MARK_SIGNED_SQL)
                    .setParameter("kid", kid)
                    // The exact signed bytes (JCS, signature excluded), so a reader can re-verify them.
                    .setParameter("body", signed.body)
                    .setParameter("signature", signed.signature)
                    .setParameter("mlDsaSignature", signed.mlDsaSignature)
                    .setParameter("proposal", proposalId)
                    .setParameter("owner", leaseOwner)
                    .executeUpdate()
                    .flatMap { updated ->
                        if (updated == 0) {
                            Uni.createFrom().item(false) // no longer pending under this lease
                        } else {
                            lifecycle.persistInTransaction(signedEvent(statement, kid, now, synthetic))
                                .replaceWith(true)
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
        const val SYNTHETIC_COLUMN = 8

        // Only a receipt whose proposal WAS approved can be signed (approved, then possibly
        // executed): a receipt row for a proposal in any other state is never signed.
        const val LOAD_PENDING_SQL = """
            SELECT r.receipt_id, r.payload_sha256, r.mcp_client_id, r.grant_id, r.approved_at, r.audit_producer,
                   r.audit_seq, r.audit_hash, r.synthetic
            FROM delegation_approval_receipts r
            JOIN delegation_payment_proposals p ON p.id = r.proposal_id
            WHERE r.proposal_id = :proposal AND r.status = 'PENDING'
              AND r.lease_owner IS NOT DISTINCT FROM CAST(:owner AS uuid)
              AND p.status IN ('APPROVED', 'EXECUTED', 'EXECUTION_FAILED')
        """
        const val MARK_SIGNED_SQL = """
            UPDATE delegation_approval_receipts
            SET status = 'SIGNED', kid = :kid, signed_body = :body, signature = :signature,
                ml_dsa_signature = CAST(:mlDsaSignature AS text), signed_at = now(),
                lease_owner = NULL, lease_until = NULL, last_error = NULL
            WHERE proposal_id = :proposal AND status = 'PENDING'
              AND lease_owner IS NOT DISTINCT FROM CAST(:owner AS uuid)
        """
    }
}

/**
 * The scheduled signer. Leases due rows in one statement, then signs each independently; a failure
 * records its reason and an exponential backoff on THAT row only.
 */
@ApplicationScoped
class ReceiptSigningJob(
    private val signing: ReceiptSigningService,
    @ConfigProperty(name = "openbank.delegation.receipt.signing-enabled", defaultValue = "true")
    private val enabled: Boolean,
) {
    // Field-injected so the constructor (used by tests) is unchanged; null in a hand-built job.
    @Inject
    lateinit var domainMetrics: DomainMetrics

    private var liveness: WorkflowLivenessRecorder? = null

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        // Disabled reports no heartbeat at all (the fleet convention): no series, so no stale alert.
        if (enabled) liveness = domainMetrics.registerWorkflowLiveness(SIGNER_WORKFLOW, SIGNER_INTERVAL)
    }

    @Suppress("TooGenericExceptionCaught") // Record committed signatures if leasing or a backoff write aborts.
    @Scheduled(
        every = "\${openbank.delegation.receipt.poll-interval:2s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-receipt-signer",
    )
    suspend fun signDue() {
        if (!enabled) return
        val owner = Ids.randomId()
        var signed = 0
        var failed = 0
        try {
            lease(owner).forEach { proposalId ->
                when (signOneRecordingFailure(proposalId, owner)) {
                    SignResult.SIGNED -> signed++
                    SignResult.FAILED -> failed++
                    SignResult.LOST_LEASE -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(succeeded = signed, failedByReason = mapOf("signing" to failed, "batch_aborted" to 1))
            throw failure
        }
        liveness?.recordRun(succeeded = signed, failedByReason = mapOf("signing" to failed))
    }

    private suspend fun lease(owner: UUID): List<UUID> = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<UUID>(LEASE_SQL)
                .setParameter("owner", owner)
                .setParameter("lease", LEASE.seconds)
                .setParameter("batch", BATCH)
                .resultList
        }
    }.awaitSuspending()

    private enum class SignResult { SIGNED, LOST_LEASE, FAILED }

    // One row's signing failure is recorded on that row instead of stopping the batch.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun signOneRecordingFailure(proposalId: UUID, owner: UUID): SignResult = try {
        if (signing.sign(proposalId, owner)) SignResult.SIGNED else SignResult.LOST_LEASE
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // The reason is the exception CLASS plus the signer's own closed prefix, never a message
        // that could name a key or carry data.
        val reason = failure.message?.substringBefore(':')?.takeIf { it in STUCK_REASONS }
            ?: failure.javaClass.simpleName
        log.warnf("approval receipt not signed yet (%s)", reason)
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(RECORD_FAILURE_SQL)
                    .setParameter("reason", reason)
                    .setParameter("proposal", proposalId)
                    .setParameter("owner", owner)
                    .executeUpdate()
            }
        }.awaitSuspending()
        SignResult.FAILED
    }

    internal companion object {
        private val log = Logger.getLogger(ReceiptSigningJob::class.java)
        val LEASE: Duration = Duration.ofSeconds(60)

        // LEASE (60 s) must outlast a whole batch of signer calls: 10 rows x 3 s timeout = 30 s.
        const val BATCH = 10
        val STUCK_REASONS =
            setOf("signer_unavailable", "signer_unconfigured", "signature_mismatch", "signature_malformed")
        const val SIGNER_WORKFLOW = "delegation-receipt-signer"
        val SIGNER_INTERVAL: Duration = Duration.ofSeconds(2)
        private const val LEASE_SQL = """
            UPDATE delegation_approval_receipts SET lease_owner = :owner,
                lease_until = now() + (:lease * interval '1 second')
            WHERE proposal_id IN (
                SELECT proposal_id FROM delegation_approval_receipts
                WHERE status = 'PENDING'
                  AND (next_attempt_at IS NULL OR next_attempt_at <= now())
                  AND (lease_until IS NULL OR lease_until < now())
                ORDER BY created_at
                LIMIT :batch
                FOR UPDATE SKIP LOCKED)
            RETURNING proposal_id
        """

        // Backoff doubles per attempt from 2 s and caps at 15 minutes: retried forever, never hot.
        private const val RECORD_FAILURE_SQL = """
            UPDATE delegation_approval_receipts
            SET attempt_count = attempt_count + 1, last_error = :reason, lease_owner = NULL, lease_until = NULL,
                next_attempt_at = now() + make_interval(secs => LEAST(900, 2 * power(2, LEAST(attempt_count, 10))))
            WHERE proposal_id = :proposal AND status = 'PENDING' AND lease_owner = :owner
        """
    }
}

/**
 * The two lag signals of ADR-0401 D4, registered at boot so a cold pod reads 0, never absent:
 * `openbank_delegation_receipt_oldest_pending_age_seconds` and
 * `openbank_delegation_receipt_stuck{reason}` (rows failing at least [STUCK_AFTER] times).
 */
@Startup
@ApplicationScoped
class ReceiptLagGauges(private val registry: MeterRegistry, private val domainMetrics: DomainMetrics) {
    private val stuck = ConcurrentHashMap<String, AtomicLong>()
    private var liveness: WorkflowLivenessRecorder? = null
    private val oldestPendingSeconds = AtomicLong()

    @PostConstruct
    fun register() {
        Gauge.builder(OLDEST_METRIC, oldestPendingSeconds) { it.get().toDouble() }.register(registry)
        REASONS.forEach { reason ->
            val cell = stuck.computeIfAbsent(reason) { AtomicLong() }
            Gauge.builder(STUCK_METRIC, cell) { it.get().toDouble() }.tag("reason", reason).register(registry)
        }
        liveness = domainMetrics.registerWorkflowLiveness(LAG_WORKFLOW, LAG_INTERVAL)
    }

    @Suppress("TooGenericExceptionCaught") // Record failed lag observations before rethrowing.
    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-receipt-lag",
    )
    suspend fun refresh() {
        try {
            publishLag()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        liveness?.recordRun(succeeded = 1)
    }

    private suspend fun publishLag() {
        val (oldest, rows) = Panache.withSession {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(OLDEST_SQL).singleResult.flatMap { age ->
                    s.createNativeQuery<Array<Any?>>(STUCK_SQL).resultList.map { age to it }
                }
            }
        }.awaitSuspending()
        oldestPendingSeconds.set((oldest as? Number)?.toLong() ?: 0L)
        val counts = rows.associate { (it[0] as String) to (it[1] as Number).toLong() }
        REASONS.forEach { stuck.getValue(it).set(counts[it] ?: 0L) }
    }

    companion object {
        const val OLDEST_METRIC = "openbank.delegation.receipt.oldest_pending_age_seconds"
        const val STUCK_METRIC = "openbank.delegation.receipt.stuck"
        const val STUCK_AFTER = 5
        private const val LAG_WORKFLOW = "delegation-receipt-lag"
        private val LAG_INTERVAL: Duration = Duration.ofSeconds(30)
        val REASONS = listOf(
            "signer_unavailable",
            "signer_unconfigured",
            "signature_mismatch",
            "signature_malformed",
            "other",
        )
        private const val OLDEST_SQL = """
            SELECT COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0)::bigint
            FROM delegation_approval_receipts WHERE status = 'PENDING'
        """
        private const val STUCK_SQL = """
            SELECT CASE WHEN last_error IN ('signer_unavailable', 'signer_unconfigured', 'signature_mismatch',
                                        'signature_malformed')
                        THEN last_error
                        ELSE 'other' END AS reason, count(*)
            FROM delegation_approval_receipts
            WHERE status = 'PENDING' AND attempt_count >= $STUCK_AFTER
            GROUP BY 1
        """
    }
}
