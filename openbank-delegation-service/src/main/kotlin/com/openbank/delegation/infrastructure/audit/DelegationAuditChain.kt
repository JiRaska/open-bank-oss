// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.audit

import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.AuditChainLink
import com.openbank.libs.audit.AuditChainOutbox
import com.openbank.libs.audit.AuditChannel
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditOutboxRecord
import com.openbank.libs.audit.HashLinkedOutboxAuditEventPublisher
import io.quarkus.arc.properties.IfBuildProperty
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.hibernate.reactive.mutiny.Mutiny
import java.time.OffsetDateTime

/**
 * delegation-service's producer-side hash-linked audit chain (ADR-0323, ADR-0401 D5).
 *
 * The append runs on the CALLER'S reactive session, so a payment-proposal decision, its
 * lifecycle outbox row and its chained audit record commit in one transaction — or not at all.
 * The per-producer lock is `SELECT … FOR UPDATE` on the head row, held until that transaction
 * commits (the contract [AuditChainOutbox] states). The returned [AuditChainLink] is the
 * decision's position in the chain: the `auditRef` an ADR-0401 receipt signs.
 */
@ApplicationScoped
class DelegationAuditChainWriter {
    /** Hash-link [event] after the current head and enqueue it, inside [session]'s transaction. */
    fun append(session: Mutiny.Session, event: AuditEvent, synthetic: Boolean): Uni<AuditChainLink> =
        appendRecord(session, synthetic) { head ->
            val envelope = AuditChain.link(event, PRODUCER, head)
            AuditOutboxRecord(
                eventId = event.eventId,
                aggregateId = AGGREGATE_ID,
                eventType = event.operation,
                payload = envelope.canonicalJson,
                link = envelope.link,
            )
        }

    internal fun appendRecord(
        session: Mutiny.Session,
        synthetic: Boolean,
        build: (AuditChainLink?) -> AuditOutboxRecord,
    ): Uni<AuditChainLink> = session.createNativeQuery<Any>(SEED_HEAD_SQL)
        .setParameter("producer", PRODUCER)
        .setParameter("genesis", AuditChain.GENESIS_HASH)
        .executeUpdate()
        .flatMap {
            session.createNativeQuery<Array<Any?>>(LOCK_HEAD_SQL).setParameter("producer", PRODUCER).singleResult
        }
        .flatMap { row ->
            val seq = (row[0] as Number).toLong()
            val head = if (seq == 0L) null else AuditChainLink(PRODUCER, seq, row[1] as String, row[2] as String)
            val record = build(head)
            session.createNativeQuery<Any>(INSERT_SQL)
                .setParameter("eventId", record.eventId)
                .setParameter("aggregateId", record.aggregateId)
                .setParameter("seq", record.link.seq)
                .setParameter("type", record.eventType)
                .setParameter("payload", record.payload)
                .setParameter("synthetic", synthetic)
                .executeUpdate()
                .flatMap {
                    session.createNativeQuery<Any>(ADVANCE_HEAD_SQL)
                        .setParameter("seq", record.link.seq)
                        .setParameter("prev", record.link.prevHash)
                        .setParameter("hash", record.link.hash)
                        .setParameter("producer", PRODUCER)
                        .executeUpdate()
                }
                .map { updated ->
                    check(updated == 1) { "delegation audit chain head missing during append" }
                    record.link
                }
        }

    companion object {
        /** The fleet's canonical service identity; deployment-prefixed application names are not. */
        const val PRODUCER = "delegation-service"
        val AGGREGATE_ID = HashLinkedOutboxAuditEventPublisher.producerAggregateId(PRODUCER)

        private const val SEED_HEAD_SQL = """
            INSERT INTO delegation_audit_chain_head (producer, seq, prev_hash, hash)
            VALUES (:producer, 0, :genesis, :genesis) ON CONFLICT (producer) DO NOTHING
        """
        private const val LOCK_HEAD_SQL =
            "SELECT seq, prev_hash, hash FROM delegation_audit_chain_head WHERE producer = :producer FOR UPDATE"
        private const val INSERT_SQL = """
            INSERT INTO delegation_audit_outbox (event_id, aggregate_id, chain_seq, event_type, payload, synthetic)
            VALUES (:eventId, :aggregateId, :seq, :type, :payload, :synthetic)
        """
        private const val ADVANCE_HEAD_SQL =
            "UPDATE delegation_audit_chain_head SET seq = :seq, prev_hash = :prev, hash = :hash WHERE producer = :producer"
    }
}

/**
 * The [AuditChainOutbox] port, so `openbank.audit.publisher=hash-linked-outbox` resolves and any
 * [com.openbank.libs.audit.AuditEventPublisher] call in this service is chained too. It joins an
 * active Panache transaction where one exists (withTransaction nests by joining).
 */
@ApplicationScoped
class DelegationAuditChainOutbox(private val writer: DelegationAuditChainWriter) : AuditChainOutbox {
    override suspend fun append(producer: String, build: (head: AuditChainLink?) -> AuditOutboxRecord) {
        // One chain per producer: an envelope built under another name would be linked after this
        // chain's head and break verification, so refuse it loudly instead.
        check(producer == DelegationAuditChainWriter.PRODUCER) {
            "audit producer must be ${DelegationAuditChainWriter.PRODUCER}"
        }
        Panache.withTransaction {
            Panache.getSession().flatMap { session -> writer.appendRecord(session, synthetic = false, build) }
        }.awaitSuspending()
    }
}

/**
 * The selected [AuditEventPublisher] under the hash-linked opt-in, as mcp-service does: it chains
 * under the fleet identity [DelegationAuditChainWriter.PRODUCER], not the deployment-prefixed
 * `quarkus.application.name` the libs publisher would use, so every record of this service is in
 * ONE chain.
 */
@ApplicationScoped
@Alternative
@Priority(HashLinkedOutboxAuditEventPublisher.PRIORITY + 1)
@IfBuildProperty(
    name = HashLinkedOutboxAuditEventPublisher.SELECTOR,
    stringValue = HashLinkedOutboxAuditEventPublisher.MODE,
)
class DelegationDurableAuditPublisher(private val writer: DelegationAuditChainWriter) : AuditEventPublisher {
    override suspend fun publish(event: AuditEvent) {
        Panache.withTransaction {
            Panache.getSession().flatMap { session -> writer.append(session, event, synthetic = false) }
        }.awaitSuspending()
    }
}

/**
 * The audit event of one payment-proposal decision. Bank-defined values only: the proposal's
 * identity, its instruction HASH and its lifecycle — never payee, IBAN, amount or reference text,
 * which the hash already binds (ADR-0401 D1).
 */
object PaymentProposalAudit {
    const val RESOURCE_TYPE = "PaymentProposal"

    /** Literal per state, so the AsyncAPI contract gate can bind every envelope name to source. */
    fun operationOf(status: PaymentProposalStatus): String = when (status) {
        PaymentProposalStatus.PENDING -> "payment-proposal.pending"
        PaymentProposalStatus.APPROVED -> "payment-proposal.approved"
        PaymentProposalStatus.REJECTED -> "payment-proposal.rejected"
        PaymentProposalStatus.EXPIRED -> "payment-proposal.expired"
        PaymentProposalStatus.EXECUTED -> "payment-proposal.executed"
        PaymentProposalStatus.EXECUTION_FAILED -> "payment-proposal.execution_failed"
    }

    fun of(proposal: PaymentProposal, now: OffsetDateTime): AuditEvent = AuditEvent(
        actorId = proposal.partyId.toString(),
        actorType = "HUMAN",
        operation = operationOf(proposal.status),
        resourceType = RESOURCE_TYPE,
        resourceId = proposal.id.toString(),
        timestamp = (proposal.decidedAt ?: now).toInstant(),
        channel = AuditChannel.API,
        payload = mapOf(
            "payloadSha256" to proposal.payloadSha256,
            "mcpClientId" to proposal.mcpClientId,
            "grantId" to proposal.grantId.toString(),
            "revision" to proposal.revision,
            "status" to proposal.status.name,
        ),
    )
}
