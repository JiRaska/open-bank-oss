// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.DelegationOutboxRepository
import com.openbank.delegation.application.port.out.ExpireOneOutcome
import com.openbank.delegation.application.port.out.MandateCheckedApproval
import com.openbank.delegation.application.port.out.PaymentProposalFunnel
import com.openbank.delegation.application.port.out.PaymentProposalFunnel.Stage
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.application.port.out.PaymentProposalStatusProjection
import com.openbank.delegation.application.port.out.ProposalCreateOutcome
import com.openbank.delegation.application.port.out.ProposalLimits
import com.openbank.delegation.application.port.out.openDuplicateOf
import com.openbank.delegation.domain.event.PaymentProposalEvents
import com.openbank.delegation.domain.model.ApprovalReceiptStatement
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.McpClientLock
import com.openbank.delegation.domain.model.McpSpendingMandate
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalClientSuspendedException
import com.openbank.delegation.domain.model.PaymentProposalNotPermittedException
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalActor
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.delegation.infrastructure.audit.DelegationAuditChainWriter
import com.openbank.delegation.infrastructure.audit.PaymentProposalAudit
import com.openbank.delegation.infrastructure.persistence.entity.PaymentProposalEntity
import com.openbank.delegation.infrastructure.receipt.ApprovalReceiptWriter
import com.openbank.libs.audit.AuditChainLink
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.OffsetDateTime
import java.util.UUID

/**
 * V38 adapter. Every state change and its lifecycle outbox row commit in ONE transaction, and every
 * transition is a revision compare-and-set on a row locked `FOR UPDATE`, so two concurrent approvals
 * of one proposal yield exactly one APPROVED and one refusal.
 */
@ApplicationScoped
@Suppress("TooManyFunctions") // one aggregate adapter keeps every proposal write and its outbox row together
class PaymentProposalRepositoryImpl(
    private val outboxRepository: DelegationOutboxRepository,
    private val objectMapper: ObjectMapper,
    private val funnel: PaymentProposalFunnel,
    private val auditChain: DelegationAuditChainWriter,
    private val receipts: ApprovalReceiptWriter,
) : PaymentProposalRepository {

    override suspend fun create(
        candidate: PaymentProposal,
        limits: ProposalLimits,
        now: OffsetDateTime,
    ): ProposalCreateOutcome {
        val expired = mutableListOf<PaymentProposal>()
        val (outcome, classified) = Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                // Serialise every create for ONE party, so the limits and the dedupe below are a
                // decision about a stable set rather than a race between two concurrent tool calls.
                session.createNativeQuery<Any>(PARTY_LOCK_SQL)
                    .setParameter("party", candidate.partyId.toString())
                    .singleResult
                    .flatMap { lockGrantOrigin(session, candidate) }
                    .flatMap { proposal ->
                        loadParty(session, proposal.partyId, PARTY_SCAN_LIMIT)
                            .flatMap { existing -> expireStale(session, existing, now, expired) }
                            .flatMap { current -> decideCreate(session, current, proposal, limits, now) }
                            .map { result -> result to proposal }
                    }
            }
        }.awaitSuspending()
        // Panache.withTransaction completes after commit. A failed insert or CAS leaves no success signal.
        expired.forEach { funnel.record(Stage.EXPIRED, it) }
        val stage = when (outcome) {
            is ProposalCreateOutcome.Created -> Stage.CREATED
            is ProposalCreateOutcome.Deduplicated -> Stage.DEDUPLICATED
            is ProposalCreateOutcome.LimitReached -> Stage.REFUSED_LIMIT
        }
        funnel.record(stage, classified)
        return outcome
    }

    /** The grant lock serializes proposal insertion with connection revocation. */
    private fun lockGrantOrigin(session: Mutiny.Session, candidate: PaymentProposal): Uni<PaymentProposal> =
        session.createNativeQuery<String>(LOCK_ACTIVE_GRANT_SQL)
            .setParameter("id", candidate.grantId)
            .resultList.map { rows ->
                val origin = rows.singleOrNull()
                    ?: throw PaymentProposalNotPermittedException("proposal grant is no longer active")
                candidate.copy(synthetic = origin.toBooleanStrictOrNull())
            }

    private fun decideCreate(
        session: Mutiny.Session,
        current: List<PaymentProposal>,
        candidate: PaymentProposal,
        limits: ProposalLimits,
        now: OffsetDateTime,
    ): Uni<ProposalCreateOutcome> {
        current.openDuplicateOf(candidate, now)?.let {
            return Uni.createFrom().item(ProposalCreateOutcome.Deduplicated(it))
        }
        val open = current.count { it.isOpen(now) }
        if (open >= limits.maxOpenPerParty) {
            return Uni.createFrom().item(
                ProposalCreateOutcome.LimitReached("at most ${limits.maxOpenPerParty} open proposals per customer"),
            )
        }
        val dayAgo = now.minusDays(1)
        val createdToday = current.count { it.createdAt.isAfter(dayAgo) }
        if (createdToday >= limits.maxCreatedPerPartyPerDay) {
            return Uni.createFrom().item(
                ProposalCreateOutcome.LimitReached(
                    "at most ${limits.maxCreatedPerPartyPerDay} proposals per customer per day",
                ),
            )
        }
        return McpMandateEnforcer.enforce(session, candidate, limits.mandateRequired, now)
            .flatMap { session.persist(PaymentProposalEntity.fromDomain(candidate)) }
            .flatMap {
                recordChange(
                    session,
                    outbox(candidate, now),
                    PaymentProposalAudit.of(candidate, ProposalActor.McpClient(candidate.mcpClientId), now),
                    candidate.synthetic == true,
                )
            }
            .replaceWith(ProposalCreateOutcome.Created(candidate))
    }

    /** Persist EXPIRED (with its event) for this party's lapsed PENDING rows before deciding. */
    private fun expireStale(
        session: Mutiny.Session,
        existing: List<PaymentProposal>,
        now: OffsetDateTime,
        expired: MutableList<PaymentProposal>,
    ): Uni<List<PaymentProposal>> {
        val stale = existing.filter {
            it.status == PaymentProposalStatus.PENDING && it.effectiveStatus(now) == PaymentProposalStatus.EXPIRED
        }.sortedBy { it.id }
        // LOCK ORDER (#18009 review): every stale row is locked, in id order, BEFORE the first write
        // takes the producer's audit chain-head lock. The head lock is always the LAST lock a proposal
        // transaction takes, so this can never wait on a row while holding the head that a concurrent
        // set-based rejection (rejectPendingForGrants: rows first, then head) is waiting for.
        var chain: Uni<Unit> = if (stale.isEmpty()) {
            Uni.createFrom().item(Unit)
        } else {
            session.createNativeQuery<Any>(LOCK_STALE_SQL)
                .setParameter("ids", stale.map { it.id })
                .resultList
                .replaceWith(Unit)
        }
        stale.forEach { proposal ->
            chain = chain.flatMap {
                write(session, proposal, proposal.expire(now), now, ProposalActor.System).replaceWith(Unit)
            }
        }
        return chain.map {
            expired.addAll(stale)
            existing.map { p -> if (p in stale) p.expire(now) else p }
        }
    }

    override suspend fun findById(id: UUID): PaymentProposal? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(FIND_BY_ID_SQL, PaymentProposalEntity::class.java)
                .setParameter("id", id)
                .resultList
                .map { rows -> rows.firstOrNull()?.toDomain() }
        }
    }.awaitSuspending()

    override suspend fun findHostedStatus(
        id: UUID,
        partyId: UUID,
        clientId: String,
        grantIds: Set<UUID>,
    ): PaymentProposalStatusProjection? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createSelectionQuery(
                """
                select p.grantId, p.debtorAccountId, p.status, p.expiresAt
                from PaymentProposalEntity p
                where p.id = :id and p.partyId = :party and p.mcpClientId = :client and p.grantId in :grants
                  and exists (
                    select 1 from DelegationGrantEntity g
                    where g.id = p.grantId and g.resourceId = p.debtorAccountId and g.status = :active
                      and g.validFrom <= :now and (g.validTo is null or g.validTo > :now)
                      and :capability member of g.capabilities
                  )
                """.trimIndent(),
                PaymentProposalStatusProjection::class.java,
            ).setParameter("id", id)
                .setParameter("party", partyId)
                .setParameter("client", clientId)
                .setParameter("grants", grantIds)
                .setParameter("active", DelegationStatus.ACTIVE)
                .setParameter("now", OffsetDateTime.now())
                .setParameter("capability", DelegationCapability.ACCOUNT_PROPOSE_PAYMENT)
                .singleResultOrNull
        }
    }.awaitSuspending()

    override suspend fun findByParty(partyId: UUID, limit: Int): List<PaymentProposal> = Panache.withSession {
        Panache.getSession().flatMap { session -> loadParty(session, partyId, limit) }
    }.awaitSuspending()

    override suspend fun approveWithinMandate(
        id: UUID,
        actor: ProposalActor,
        mandateRequired: Boolean,
        transition: (PaymentProposal) -> PaymentProposal,
    ): MandateCheckedApproval? = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(FIND_BY_ID_SQL, PaymentProposalEntity::class.java)
                .setParameter("id", id)
                .resultList
                .flatMap { found ->
                    val proposal = found.firstOrNull()?.toDomain()
                        ?: return@flatMap Uni.createFrom().nullItem<MandateCheckedApproval>()
                    // The client must be active before taking either of the row locks.
                    lockActiveClient(session, id, proposal.mcpClientId)
                        .flatMap {
                            session.createNativeQuery<String>(McpMandateEnforcer.LOCK_GRANT_FOR_APPROVAL_SQL)
                                .setParameter("grant", proposal.grantId)
                                .resultList
                        }
                        .flatMap {
                            session.createNativeQuery(LOCK_BY_ID_SQL, PaymentProposalEntity::class.java)
                                .setParameter("id", id).resultList
                        }
                        .flatMap { rows ->
                            val current = rows.firstOrNull()?.toDomain()
                                ?: return@flatMap Uni.createFrom().nullItem<MandateCheckedApproval>()
                            val now = OffsetDateTime.now()
                            McpMandateEnforcer.enforce(session, current, mandateRequired, now).flatMap { checked ->
                                val next = transition(current)
                                // The checked mandate is written by the SAME update as the transition (the
                                // proposal's state-graph trigger refuses a second update of the row), which
                                // also writes the hash-linked audit record attributed to [actor].
                                write(session, current, next, now, actor, checked)
                                    .replaceWith(MandateCheckedApproval(next, checked?.id, checked?.revision))
                            }
                        }
                }
        }
    }.awaitSuspending()

    override suspend fun checkedMandate(id: UUID): MandateCheckedApproval? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(FIND_BY_ID_SQL, PaymentProposalEntity::class.java)
                .setParameter("id", id)
                .resultList
                .map { rows ->
                    rows.firstOrNull()?.let {
                        MandateCheckedApproval(it.toDomain(), it.checkedMandateId, it.checkedMandateRevision)
                    }
                }
        }
    }.awaitSuspending()

    override suspend fun transition(
        id: UUID,
        actor: ProposalActor,
        transition: (PaymentProposal) -> PaymentProposal,
    ): PaymentProposal? = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(LOCK_BY_ID_SQL, PaymentProposalEntity::class.java)
                .setParameter("id", id)
                .resultList
                .flatMap { rows ->
                    val current = rows.firstOrNull()?.toDomain() ?: return@flatMap Uni.createFrom().nullItem()
                    val now = OffsetDateTime.now()
                    val next = transition(current)
                    write(session, current, next, now, actor).replaceWith(next)
                }
        }
    }.awaitSuspending()

    override suspend fun requireClientActive(id: UUID) {
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Any>(CLIENT_OF_SQL).setParameter("id", id).resultList.flatMap { clients ->
                    val clientId = clients.firstOrNull() as? String ?: return@flatMap Uni.createFrom().voidItem()
                    lockActiveClient(session, id, clientId)
                }
            }
        }.awaitSuspending()
    }

    private fun lockActiveClient(session: Mutiny.Session, id: UUID, clientId: String): Uni<Void> =
        session.createNativeQuery<Any>(CLIENT_SHARED_LOCK_SQL)
            .setParameter("key", McpClientLock.key(clientId))
            .singleResult
            .flatMap {
                session.createNativeQuery<Any>(CLIENT_SUSPENDED_SQL)
                    .setParameter("client", clientId)
                    .resultList
            }
            .flatMap { suspended ->
                if (suspended.isNotEmpty()) {
                    Uni.createFrom().failure(PaymentProposalClientSuspendedException(id))
                } else {
                    Uni.createFrom().voidItem()
                }
            }

    override suspend fun findPartiesWithDueExpiry(now: OffsetDateTime, limit: Int, skip: Set<UUID>): List<UUID> =
        Panache.withSession {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<UUID>(DUE_PARTIES_SQL, UUID::class.java)
                    .setParameter("now", now)
                    .setParameter("skip", skipList(skip))
                    .setParameter("limit", limit)
                    .resultList
            }
        }.awaitSuspending()

    override suspend fun findDueIdsForParty(
        partyId: UUID,
        now: OffsetDateTime,
        limit: Int,
        skip: Set<UUID>,
    ): List<UUID> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<UUID>(DUE_IDS_FOR_PARTY_SQL, UUID::class.java)
                .setParameter("party", partyId)
                .setParameter("now", now)
                .setParameter("skip", skipList(skip))
                .setParameter("limit", limit)
                .resultList
        }
    }.awaitSuspending()

    /**
     * The sweep's write, one row per transaction (see the port). Each row moves through the
     * aggregate's [PaymentProposal.expire] and the same [write] (revision compare-and-set + outbox
     * row) every other transition uses; a row whose load or write fails rolls back alone.
     */
    override suspend fun expireOne(partyId: UUID, id: UUID, now: OffsetDateTime): ExpireOneOutcome {
        val outcome = Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Boolean>(PARTY_TRY_LOCK_SQL, Boolean::class.javaObjectType)
                    .setParameter("party", partyId.toString())
                    .singleResult
                    .flatMap { acquired ->
                        if (acquired != true) {
                            Uni.createFrom().item<ExpireOneOutcome>(ExpireOneOutcome.PartyBusy)
                        } else {
                            session.createNativeQuery(LOCK_DUE_ONE_SQL, PaymentProposalEntity::class.java)
                                .setParameter("id", id)
                                .setParameter("party", partyId)
                                .setParameter("now", now)
                                .resultList
                                .flatMap { rows -> expireRow(session, rows.firstOrNull(), now) }
                        }
                    }
            }
        }.awaitSuspending()
        // Panache.withTransaction completes after commit: a rolled-back row records nothing.
        if (outcome is ExpireOneOutcome.Expired) funnel.record(Stage.EXPIRED, outcome.proposal)
        return outcome
    }

    private fun expireRow(
        session: Mutiny.Session,
        row: PaymentProposalEntity?,
        now: OffsetDateTime,
    ): Uni<ExpireOneOutcome> {
        if (row == null) return Uni.createFrom().item(ExpireOneOutcome.NotDue)
        val current = row.toDomain()
        val expired = current.expire(now)
        // The sweep is delegation-service's own decision: a SYSTEM expiry, audited like every change.
        return write(session, current, expired, now, ProposalActor.System)
            .replaceWith(ExpireOneOutcome.Expired(expired))
    }

    /** Proposal ids as one text parameter (`string_to_array`), so an empty set needs no special case. */
    private fun skipList(skip: Set<UUID>): String = skip.joinToString(",")

    /**
     * Set-based on purpose: a grant revocation must NEVER be blocked by a proposal row. No row is
     * loaded through the domain (a legacy or malformed row would fail validation there and abort
     * the revoke); one UPDATE moves every PENDING row of the grant to REJECTED and RETURNING
     * supplies just the columns the lifecycle event carries.
     *
     * ONE statement covers every grant in [grantIds], so all of their rows are locked (in id order)
     * before the first chain-head write. Rejecting grant by grant inside one transaction would lock
     * grant N's rows while already holding the head from grant N-1: a lock-order inversion against
     * an approve.
     */
    override fun rejectPendingForGrants(grantIds: Collection<UUID>, now: OffsetDateTime): Uni<Void> {
        if (grantIds.isEmpty()) return Uni.createFrom().voidItem()
        return Panache.getSession().flatMap { session ->
            session.createNativeQuery<Array<Any?>>(REJECT_BY_GRANT_SQL)
                .setParameter("grants", grantIds.distinct())
                .setParameter("now", now)
                .resultList
                .flatMap { rows ->
                    var chain: Uni<Void> = Uni.createFrom().voidItem()
                    rows.forEach { row ->
                        chain = chain.flatMap {
                            recordChange(
                                session,
                                rejectedOutbox(row, now),
                                rejectedAudit(row, now),
                                row[COL_SYNTHETIC] == true,
                            ).replaceWithVoid()
                        }
                    }
                    chain
                }
        }
    }

    private fun rejectedOutbox(row: Array<Any?>, now: OffsetDateTime): OutboxMessage {
        val event = PaymentProposalEvents.forStatus(
            aggregateId = row[COL_ID] as UUID,
            partyId = row[COL_PARTY] as UUID,
            grantId = row[COL_GRANT] as UUID,
            mcpClientId = row[COL_CLIENT] as String,
            status = PaymentProposalStatus.REJECTED,
            revision = (row[COL_REVISION] as Number).toLong(),
            operationType = PaymentProposalOperationType.valueOf(row[COL_OPERATION] as String),
            amount = (row[COL_AMOUNT] as java.math.BigDecimal).toPlainString(),
            currency = row[COL_CURRENCY].toString(),
            payloadSha256 = row[COL_HASH].toString(),
            expiresAt = toOffset(row[COL_EXPIRES]),
            executedPaymentId = null,
            occurredAt = now.toInstant(),
        )
        return OutboxMessage(
            aggregateId = event.aggregateId,
            eventType = event.eventType,
            payload = objectMapper.writeValueAsString(event),
            createdAt = event.occurredAt,
            synthetic = row[COL_SYNTHETIC] == true,
        )
    }

    private fun rejectedAudit(row: Array<Any?>, now: OffsetDateTime) = PaymentProposalAudit.event(
        PaymentProposalAudit.Change(
            proposalId = row[COL_ID] as UUID,
            grantId = row[COL_GRANT] as UUID,
            mcpClientId = row[COL_CLIENT] as String,
            payloadSha256 = row[COL_HASH].toString(),
            revision = (row[COL_REVISION] as Number).toLong(),
            status = PaymentProposalStatus.REJECTED,
            at = now,
        ),
        ProposalActor.System,
    )

    /**
     * THE ONLY place a proposal state change is recorded: its lifecycle outbox row and its
     * hash-linked audit record, in the caller's transaction (ADR-0401 D5). Every status-changing
     * path above goes through here, so none can record a change without its audit record;
     * `PaymentProposalAuditCoverageTest` fails if anything else in this file writes the outbox.
     */
    private fun recordChange(
        session: Mutiny.Session,
        lifecycle: OutboxMessage,
        audit: AuditEvent,
        synthetic: Boolean,
    ): Uni<AuditChainLink> = outboxRepository.persistInTransaction(lifecycle)
        .flatMap { auditChain.append(session, audit, synthetic) }

    private fun receiptStatement(proposal: PaymentProposal, link: AuditChainLink, now: OffsetDateTime) =
        ApprovalReceiptStatement(
            receiptId = Ids.newId(),
            proposalId = proposal.id,
            payloadSha256 = proposal.payloadSha256,
            mcpClientId = proposal.mcpClientId,
            grantId = proposal.grantId,
            approvedAt = (proposal.decidedAt ?: now).toInstant(),
            auditProducer = link.producer,
            auditSeq = link.seq,
            auditHash = link.hash,
        )

    private fun toOffset(value: Any?): OffsetDateTime = when (value) {
        is OffsetDateTime -> value
        is java.time.Instant -> value.atOffset(java.time.ZoneOffset.UTC)
        is java.time.LocalDateTime -> value.atOffset(java.time.ZoneOffset.UTC)
        is java.sql.Timestamp -> value.toInstant().atOffset(java.time.ZoneOffset.UTC)
        else -> error("unexpected expires_at type ${value?.javaClass}")
    }

    private fun write(
        session: Mutiny.Session,
        current: PaymentProposal,
        next: PaymentProposal,
        now: OffsetDateTime,
        actor: ProposalActor,
        checked: McpSpendingMandate? = null,
    ): Uni<Void> {
        require(next.id == current.id && next.payloadSha256 == current.payloadSha256) {
            "a proposal transition cannot change its identity or instruction"
        }
        require(next.revision == current.revision + 1) { "a proposal transition advances the revision by one" }
        val approvalWrite = current.status == PaymentProposalStatus.PENDING &&
            next.status == PaymentProposalStatus.APPROVED
        val evidence = next.fraudEvidence
        val assessed = evidence as? ProposalFraudEvidence.Assessed
        val unavailable = evidence as? ProposalFraudEvidence.Unavailable
        val update = if (approvalWrite) {
            session.createNativeQuery<Any>(UPDATE_APPROVAL_SQL)
                .setParameter("mandate", checked?.id)
                .setParameter("mandateRevision", checked?.revision)
                .setParameter(
                    "fraudStatus",
                    when (evidence) {
                        is ProposalFraudEvidence.Assessed -> "ASSESSED"
                        is ProposalFraudEvidence.Unavailable -> "VERDICT_UNAVAILABLE"
                        null -> null
                    },
                )
                .setParameter("fraudVerdict", assessed?.verdict?.name)
                .setParameter("fraudRuleVersion", assessed?.ruleVersion)
                .setParameter("fraudShadowVerdict", assessed?.shadowVerdict?.name)
                .setParameter("fraudShadowScore", assessed?.shadowScore)
                .setParameter("fraudShadowReasons", assessed?.shadowReasons?.joinToString(","))
                .setParameter("fraudShadowModelVersion", assessed?.shadowModelVersion)
                .setParameter("fraudUnavailableCause", unavailable?.cause?.name)
        } else {
            session.createNativeQuery<Any>(UPDATE_SQL)
        }
        return update
            .setParameter("status", next.status.name)
            .setParameter("revision", next.revision)
            .setParameter("decidedAt", next.decidedAt)
            .setParameter("paymentId", next.executedPaymentId)
            .setParameter("id", current.id)
            .setParameter("expectedRevision", current.revision)
            .executeUpdate()
            .flatMap { count ->
                if (count != 1) {
                    Uni.createFrom().failure(
                        IllegalStateException("payment proposal ${current.id} changed concurrently"),
                    )
                } else {
                    recordChange(
                        session,
                        outbox(next, now),
                        PaymentProposalAudit.of(next, actor, now),
                        next.synthetic == true,
                    ).flatMap { link ->
                        // ADR-0401 D3: an approval enqueues its receipt in the SAME transaction,
                        // signing the chain position just written; the signature comes after commit.
                        if (next.status == PaymentProposalStatus.APPROVED) {
                            receipts.enqueue(session, receiptStatement(next, link, now), next.synthetic == true)
                        } else {
                            Uni.createFrom().voidItem()
                        }
                    }
                }
            }
    }

    private fun loadParty(session: Mutiny.Session, partyId: UUID, limit: Int): Uni<List<PaymentProposal>> =
        session.createNativeQuery(FIND_BY_PARTY_SQL, PaymentProposalEntity::class.java)
            .setParameter("party", partyId)
            .setMaxResults(limit)
            .resultList
            .map { rows -> rows.map { it.toDomain() } }

    private fun outbox(proposal: PaymentProposal, now: OffsetDateTime): OutboxMessage {
        val event = PaymentProposalEvents.of(proposal, now.toInstant())
        return OutboxMessage(
            aggregateId = event.aggregateId,
            eventType = event.eventType,
            payload = objectMapper.writeValueAsString(event),
            createdAt = event.occurredAt,
            synthetic = proposal.synthetic == true,
        )
    }

    private companion object {
        // Column positions of REJECT_BY_GRANT_SQL's RETURNING list.
        const val COL_ID = 0
        const val COL_PARTY = 1
        const val COL_GRANT = 2
        const val COL_CLIENT = 3
        const val COL_REVISION = 4
        const val COL_OPERATION = 5
        const val COL_AMOUNT = 6
        const val COL_CURRENCY = 7
        const val COL_HASH = 8
        const val COL_EXPIRES = 9
        const val COL_SYNTHETIC = 10

        /** Enough to cover the daily limit and every open proposal; a party can never exceed it. */
        const val PARTY_SCAN_LIMIT = 200
        const val PARTY_LOCK_SQL =
            "select 1 from (select pg_advisory_xact_lock(hashtextextended('payment-proposal:' || :party, 0))) l"
        const val PARTY_TRY_LOCK_SQL =
            "select pg_try_advisory_xact_lock(hashtextextended('payment-proposal:' || :party, 0))"
        const val DUE_PARTIES_SQL = """
            select party_id from delegation_payment_proposals
             where status = 'PENDING' and expires_at <= :now
               and cast(id as text) <> all(string_to_array(:skip, ','))
             group by party_id
             order by min(expires_at), party_id
             limit :limit
        """
        const val DUE_IDS_FOR_PARTY_SQL = """
            select id from delegation_payment_proposals
             where party_id = :party and status = 'PENDING' and expires_at <= :now
               and cast(id as text) <> all(string_to_array(:skip, ','))
             order by expires_at, id
             limit :limit
        """
        const val LOCK_DUE_ONE_SQL = """
            select * from delegation_payment_proposals
             where id = :id and party_id = :party and status = 'PENDING' and expires_at <= :now
             for update skip locked
        """
        const val LOCK_ACTIVE_GRANT_SQL = """
            select coalesce((
                select cast(s.synthetic as text)
                from mcp_connect_requests c
                join mcp_connect_selected_accounts s on s.request_ref = c.request_ref and s.account_id = g.resource_id
                where c.connection_id = g.mcp_connection_id and c.party_id = g.grantor_party_id
                  and c.client_id = g.grantee_client_id and s.grant_id = g.id
            ), 'unknown')
            from delegation_grants g
            where g.id = :id and g.status = 'ACTIVE' and g.valid_from <= statement_timestamp()
              and (g.valid_to is null or g.valid_to > statement_timestamp())
            for share of g
        """
        const val FIND_BY_ID_SQL = "select * from delegation_payment_proposals where id = :id"
        const val LOCK_BY_ID_SQL = "$FIND_BY_ID_SQL for update"
        const val CLIENT_OF_SQL = "select mcp_client_id from delegation_payment_proposals where id = :id"
        const val CLIENT_SHARED_LOCK_SQL =
            "select 1 from (select pg_advisory_xact_lock_shared(hashtextextended(:key, 0))) as l"
        const val CLIENT_SUSPENDED_SQL =
            "select 1 from mcp_client_suspensions where client_id = :client and state = 'SUSPENDED'"
        const val LOCK_STALE_SQL =
            "SELECT id FROM delegation_payment_proposals WHERE id IN (:ids) ORDER BY id FOR UPDATE"
        const val REJECT_BY_GRANT_SQL = """
            update delegation_payment_proposals
               set status = 'REJECTED', revision = revision + 1, decided_at = :now
             where id in (
                   -- Rows locked in id order, like the create path's stale-row lock: two
                   -- transactions over overlapping rows can never lock them in opposite orders.
                   select id from delegation_payment_proposals
                    where grant_id in (:grants) and status = 'PENDING'
                    order by id
                      for update)
         returning id, party_id, grant_id, mcp_client_id, revision, operation_type, amount, currency,
                   payload_sha256, expires_at, synthetic
        """
        const val FIND_BY_PARTY_SQL =
            "select * from delegation_payment_proposals where party_id = :party order by created_at desc, id"
        const val UPDATE_APPROVAL_SQL = """
            update delegation_payment_proposals
               set status = :status, revision = :revision, decided_at = :decidedAt, executed_payment_id = :paymentId,
                   checked_mandate_id = :mandate, checked_mandate_revision = :mandateRevision,
                   fraud_evidence_status = :fraudStatus, fraud_verdict = :fraudVerdict,
                   fraud_rule_version = :fraudRuleVersion, fraud_shadow_verdict = :fraudShadowVerdict,
                   fraud_shadow_score = :fraudShadowScore, fraud_shadow_reasons = :fraudShadowReasons,
                   fraud_shadow_model_version = :fraudShadowModelVersion,
                   fraud_unavailable_cause = :fraudUnavailableCause
             where id = :id and revision = :expectedRevision
        """
        const val UPDATE_SQL = """
            update delegation_payment_proposals
               set status = :status, revision = :revision, decided_at = :decidedAt, executed_payment_id = :paymentId
             where id = :id and revision = :expectedRevision
        """
    }
}
