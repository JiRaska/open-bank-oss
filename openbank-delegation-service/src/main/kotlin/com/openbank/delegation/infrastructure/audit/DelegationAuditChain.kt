// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.audit

import com.openbank.delegation.application.port.out.DelegationOutboxRepository
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalActor
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.AuditChainLink
import com.openbank.libs.audit.AuditChainOutbox
import com.openbank.libs.audit.AuditChannel
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditOutboxRecord
import com.openbank.libs.audit.HashLinkedOutboxAuditEventPublisher
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.arc.properties.IfBuildProperty
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.hibernate.reactive.mutiny.Mutiny
import java.time.OffsetDateTime
import java.util.UUID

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
class DelegationAuditChainWriter(private val outbox: DelegationOutboxRepository) {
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
            // The link is a plain row in the EXISTING lifecycle outbox, in this same transaction;
            // its event id IS the audit event id, which audit-service deduplicates on.
            outbox.persistInTransaction(
                OutboxMessage(
                    eventId = record.eventId,
                    aggregateId = record.aggregateId,
                    eventType = record.eventType,
                    payload = record.payload,
                    synthetic = synthetic,
                ),
            )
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
        private const val ADVANCE_HEAD_SQL =
            "UPDATE delegation_audit_chain_head SET seq = :seq, prev_hash = :prev, hash = :hash " +
                "WHERE producer = :producer"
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
 * The audit event of one payment-proposal state change. Bank-defined values only: the proposal's
 * identity, its instruction HASH and its lifecycle — never payee, IBAN, amount or reference text,
 * which the hash already binds (ADR-0401 D1). The actor is the one that caused the change
 * ([ProposalActor]); a system-driven rejection has its own operation name, so it can never read as
 * the customer's decision.
 */
object PaymentProposalAudit {
    const val RESOURCE_TYPE = "PaymentProposal"
    const val ACTOR_TYPE_HUMAN = "HUMAN"
    const val ACTOR_TYPE_AI_AGENT = "AI_AGENT"
    const val ACTOR_TYPE_SYSTEM = "SYSTEM"

    /** Every operation this producer chains: routed to openbank.delegation.audit-chain. */
    val OPERATIONS: Set<String> = setOf(
        "payment-proposal.created",
        "payment-proposal.approved",
        "payment-proposal.rejected",
        "payment-proposal.system_rejected",
        "payment-proposal.expired",
        "payment-proposal.executed",
        "payment-proposal.execution_failed",
    )

    /** Literal per (state, cause), so the AsyncAPI contract gate binds every envelope name to source. */
    fun operationOf(status: PaymentProposalStatus, actor: ProposalActor): String = when (status) {
        PaymentProposalStatus.PENDING -> "payment-proposal.created"
        PaymentProposalStatus.APPROVED -> "payment-proposal.approved"
        PaymentProposalStatus.REJECTED ->
            if (actor is ProposalActor.Customer) "payment-proposal.rejected" else "payment-proposal.system_rejected"
        PaymentProposalStatus.EXPIRED -> "payment-proposal.expired"
        PaymentProposalStatus.EXECUTED -> "payment-proposal.executed"
        PaymentProposalStatus.EXECUTION_FAILED -> "payment-proposal.execution_failed"
    }

    /** The audit event for a fully loaded proposal. */
    fun of(proposal: PaymentProposal, actor: ProposalActor, now: OffsetDateTime): AuditEvent = event(
        Change(
            proposalId = proposal.id,
            grantId = proposal.grantId,
            mcpClientId = proposal.mcpClientId,
            payloadSha256 = proposal.payloadSha256,
            revision = proposal.revision,
            status = proposal.status,
            at = occurredAt(proposal, now),
        ),
        actor,
    )

    /**
     * When THIS change happened. `decidedAt` is the decision time and stays on the row after it, so
     * it is right only for the decision itself (APPROVED / REJECTED); an execution outcome or an
     * expiry recorded later must carry its own transition time, never the approval's.
     */
    internal fun occurredAt(proposal: PaymentProposal, now: OffsetDateTime): OffsetDateTime = when (proposal.status) {
        PaymentProposalStatus.APPROVED, PaymentProposalStatus.REJECTED -> proposal.decidedAt ?: now
        else -> now
    }

    /** The fields an audit record needs — also all a set-based write's RETURNING row supplies. */
    data class Change(
        val proposalId: UUID,
        val grantId: UUID,
        val mcpClientId: String,
        val payloadSha256: String,
        val revision: Long,
        val status: PaymentProposalStatus,
        val at: OffsetDateTime,
    )

    fun event(change: Change, actor: ProposalActor): AuditEvent {
        val (actorId, actorType) = when (actor) {
            is ProposalActor.Customer -> actor.partyId.toString() to ACTOR_TYPE_HUMAN
            is ProposalActor.McpClient -> actor.clientId to ACTOR_TYPE_AI_AGENT
            ProposalActor.System -> DelegationAuditChainWriter.PRODUCER to ACTOR_TYPE_SYSTEM
        }
        return AuditEvent(
            actorId = actorId,
            actorType = actorType,
            operation = operationOf(change.status, actor),
            resourceType = RESOURCE_TYPE,
            resourceId = change.proposalId.toString(),
            timestamp = change.at.toInstant(),
            channel = if (actor is ProposalActor.McpClient) AuditChannel.MCP else AuditChannel.API,
            payload = mapOf(
                "payloadSha256" to change.payloadSha256,
                "mcpClientId" to change.mcpClientId,
                "grantId" to change.grantId.toString(),
                "revision" to change.revision,
                "status" to change.status.name,
            ),
        )
    }
}
