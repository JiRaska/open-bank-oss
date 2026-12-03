// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.openbank.delegation.application.port.out.McpClientActionCreateOutcome
import com.openbank.delegation.application.port.out.McpClientActionDecision
import com.openbank.delegation.application.port.out.McpClientAggregate
import com.openbank.delegation.application.port.out.McpOperatorAudit
import com.openbank.delegation.application.port.out.McpOperatorConnectionView
import com.openbank.delegation.application.port.out.McpOperatorGrantView
import com.openbank.delegation.application.port.out.McpOperatorReadModel
import com.openbank.delegation.application.port.out.McpOperatorStore
import com.openbank.delegation.application.port.out.SuspendOutcome
import com.openbank.delegation.application.usecase.McpJktRefHasher
import com.openbank.delegation.domain.event.McpClientSuspended
import com.openbank.delegation.domain.event.McpClientUnsuspended
import com.openbank.delegation.domain.event.McpOperatorActionRecorded
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.BreakGlassReview
import com.openbank.delegation.domain.model.BreakGlassReviewState
import com.openbank.delegation.domain.model.McpClientAction
import com.openbank.delegation.domain.model.McpClientActionApproval
import com.openbank.delegation.domain.model.McpClientActionOperation
import com.openbank.delegation.domain.model.McpClientLock
import com.openbank.delegation.domain.model.McpClientSuspension
import com.openbank.delegation.domain.model.McpClientSuspensionState
import com.openbank.delegation.domain.model.McpOperatorConflict
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.ProposalState
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.util.UUID

/**
 * Postgres store for the ADR-0384 D4 operator controls. Every write is one transaction that also
 * carries its outbox event; reads that power the admin view go through the Vert.x pool and return
 * counts or one party's own connections, never a party list.
 */
@ApplicationScoped
@Suppress("TooManyFunctions") // one aggregate family: suspension, review, approval, connection close
class McpOperatorStoreImpl(
    private val pool: Pool,
    private val connections: McpConnectRequestStore,
    private val lifecycle: McpLifecycleOutbox,
    private val jktRefs: McpJktRefHasher,
) : McpOperatorStore,
    McpOperatorReadModel {

    override suspend fun isSuspended(clientId: String): Boolean = pool.preparedQuery(IS_SUSPENDED)
        .execute(Tuple.of(clientId)).awaitSuspending().rowCount() == 1

    override suspend fun findSuspension(clientId: String): McpClientSuspension? = pool.preparedQuery(FIND_SUSPENSION)
        .execute(Tuple.of(clientId)).awaitSuspending().firstOrNull()?.suspension()

    override suspend fun suspend(
        clientId: String,
        actor: String,
        reason: McpOperatorReasonCode,
        at: Instant,
    ): SuspendOutcome = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            lockClient(session, clientId).flatMap {
                session.createNativeQuery<Any>(SUSPEND)
                    .setParameter("client", clientId)
                    .setParameter("actor", actor)
                    .setParameter("reason", reason.name)
                    .setParameter("at", at)
                    .resultList
                    .flatMap { rows ->
                        val revision = rows.firstOrNull()?.let { (it as Number).toLong() }
                        if (revision == null) {
                            // Already suspended: nothing changes, but the attempt is still an operator
                            // write and is audited (outcome NOOP), in the same transaction.
                            readSuspension(session, clientId).flatMap { current ->
                                lifecycle.persist(
                                    session,
                                    listOf(
                                        McpOperatorActionRecorded(
                                            operation = "breakglass.mcpClientSuspend",
                                            actor = actor,
                                            clientId = clientId,
                                            connectionId = null,
                                            approvalId = null,
                                            reviewId = null,
                                            reasonCode = reason.name,
                                            outcome = "NOOP",
                                            occurredAt = at,
                                        ),
                                    ),
                                ).replaceWith(
                                    SuspendOutcome(requireNotNull(current) { "suspension row vanished" }, null, false),
                                )
                            }
                        } else {
                            val review = BreakGlassReview(
                                id = Ids.newId(),
                                clientId = clientId,
                                suspensionRevision = revision,
                                openedBy = actor,
                                openedAt = at,
                                dueAt = at.plus(BreakGlassReview.DUE_AFTER),
                            )
                            val suspension = McpClientSuspension(
                                clientId,
                                McpClientSuspensionState.SUSPENDED,
                                revision,
                                actor,
                                reason,
                                at,
                            )
                            insertReview(session, review)
                                .flatMap {
                                    lifecycle.persist(
                                        session,
                                        listOf(
                                            McpClientSuspended(clientId, revision, reason.name, at),
                                            McpOperatorActionRecorded(
                                                operation = "breakglass.mcpClientSuspend",
                                                actor = actor,
                                                clientId = clientId,
                                                connectionId = null,
                                                approvalId = null,
                                                reviewId = review.id,
                                                reasonCode = reason.name,
                                                outcome = "SUSPENDED",
                                                occurredAt = at,
                                            ),
                                        ),
                                    )
                                }
                                .replaceWith(SuspendOutcome(suspension, review, true))
                        }
                    }
            }
        }
    }.awaitSuspending()

    override suspend fun revokeConnection(
        connectionId: UUID,
        reason: McpRevocationReason,
        audit: McpOperatorAudit,
    ): Int? = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Any>(CONNECTION_CLIENT).setParameter("connection", connectionId).resultList
                .flatMap { clients ->
                    val clientId = clients.firstOrNull() as? String
                    if (clientId == null) {
                        Uni.createFrom().nullItem<Int>()
                    } else {
                        session.createNativeQuery<Array<Any?>>(OPERATOR_REVOKE)
                            .setParameter("connection", connectionId)
                            .setParameter("reason", reason.wire)
                            .resultList
                            .flatMap { rows -> closeRevoked(session, rows, reason) }
                            .flatMap { revoked ->
                                lifecycle.persist(
                                    session,
                                    listOf(
                                        audit.record(
                                            clientId,
                                            connectionId = connectionId,
                                            outcome = "REVOKED_$revoked",
                                        ),
                                    ),
                                ).replaceWith(revoked)
                            }
                    }
                }
        }
    }.awaitSuspending()

    private fun closeRevoked(session: Mutiny.Session, rows: List<Array<Any?>>, reason: McpRevocationReason): Uni<Int> =
        connections.rejectPending(rows)
            .flatMap { connections.emitRevoked(session, rows, reason) }
            .replaceWith(rows.count { it[0] != null })

    override suspend fun createApproval(candidate: McpClientActionApproval): McpClientActionCreateOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Any>(INSERT_APPROVAL)
                    .setParameter("id", candidate.id)
                    .setParameter("client", candidate.action.clientId)
                    .setParameter("operation", candidate.action.operation.name)
                    .setParameter("reason", candidate.action.reasonCode.name)
                    .setParameter("requestKey", candidate.requestKey)
                    .setParameter("proposedBy", candidate.proposedBy)
                    .setParameter("proposedAt", candidate.proposedAt)
                    .setParameter("expectedRevision", candidate.expectedSuspensionRevision)
                    .executeUpdate()
                    .flatMap { inserted ->
                        approvalByKey(session, candidate.proposedBy, candidate.requestKey).flatMap {
                            val approval = requireNotNull(it) { "approval insert/replay produced no row" }
                            if (inserted == 1) {
                                lifecycle.persist(
                                    session,
                                    listOf(
                                        McpOperatorActionRecorded(
                                            operation = proposeOperation(approval),
                                            actor = approval.proposedBy,
                                            clientId = approval.action.clientId,
                                            connectionId = null,
                                            approvalId = approval.id,
                                            reviewId = null,
                                            reasonCode = approval.action.reasonCode.name,
                                            outcome = "PROPOSED",
                                            occurredAt = approval.proposedAt,
                                        ),
                                    ),
                                ).replaceWith(
                                    McpClientActionCreateOutcome.Created(approval) as McpClientActionCreateOutcome,
                                )
                            } else {
                                Uni.createFrom().item(McpClientActionCreateOutcome.Replayed(approval))
                            }
                        }
                    }
            }
        }.awaitSuspending()

    override suspend fun findApproval(id: UUID): McpClientActionApproval? = Panache.withSession {
        Panache.getSession().flatMap { approvalBy(it, "id = :id", "id", id, lock = false) }
    }.awaitSuspending()

    override suspend fun findApprovalByRequestKey(actor: String, requestKey: String): McpClientActionApproval? =
        Panache.withSession { Panache.getSession().flatMap { approvalByKey(it, actor, requestKey) } }.awaitSuspending()

    /** X-Request-ID is scoped to its maker: another operator's key never replays (or blocks) this one. */
    private fun approvalByKey(
        session: Mutiny.Session,
        actor: String,
        requestKey: String,
    ): Uni<McpClientActionApproval?> =
        session.createNativeQuery<Array<Any?>>("$SELECT_APPROVAL WHERE proposed_by = :actor AND request_key = :key")
            .setParameter("actor", actor)
            .setParameter("key", requestKey)
            .resultList
            .map { rows -> rows.firstOrNull()?.let { approvalOf(it) } }

    override suspend fun listApprovals(state: ProposalState?, limit: Int): List<McpClientActionApproval> =
        Panache.withSession {
            Panache.getSession().flatMap { session ->
                val filter = if (state == null) "" else " WHERE state = :state"
                val query = session.createNativeQuery<Array<Any?>>(
                    "$SELECT_APPROVAL$filter ORDER BY proposed_at ASC LIMIT :limit",
                )
                    .setParameter("limit", limit)
                (if (state == null) query else query.setParameter("state", state.name)).resultList
            }
        }.awaitSuspending().map { approvalOf(it) }

    override suspend fun decideAtomically(
        id: UUID,
        decide: (McpClientActionApproval, McpClientSuspension?) -> McpClientActionDecision,
    ): McpClientActionApproval? = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            approvalBy(session, "id = :id", "id", id, lock = true).flatMap { approval ->
                if (approval == null) {
                    Uni.createFrom().nullItem<McpClientActionApproval>()
                } else {
                    // Lock order here: approval row (above), client advisory lock, suspension row.
                    // Suspend and activation take the client lock then the suspension row and never
                    // an approval row, so no lock cycle is possible.
                    lockClient(session, approval.action.clientId).flatMap {
                        readSuspension(session, approval.action.clientId, lock = true)
                    }.flatMap { suspension ->
                        val decision = decide(approval, suspension)
                        persistDecision(session, decision).flatMap { decided ->
                            if (decision is McpClientActionDecision.Replayed) {
                                Uni.createFrom().item(decided)
                            } else {
                                lifecycle.persist(
                                    session,
                                    listOf(
                                        McpOperatorActionRecorded(
                                            operation = "delegation.mcpClientAction.decide",
                                            actor = requireNotNull(decided.decidedBy),
                                            clientId = decided.action.clientId,
                                            connectionId = null,
                                            approvalId = decided.id,
                                            reviewId = null,
                                            reasonCode = decided.action.reasonCode.name,
                                            outcome = "${decided.action.operation.name}_${decided.state.name}",
                                            occurredAt = requireNotNull(decided.decidedAt),
                                        ),
                                    ),
                                ).replaceWith(decided)
                            }
                        }
                    }
                }
            }
        }
    }.awaitSuspending()

    private fun persistDecision(
        session: Mutiny.Session,
        decision: McpClientActionDecision,
    ): Uni<McpClientActionApproval> = when (decision) {
        is McpClientActionDecision.Replayed -> Uni.createFrom().item(decision.approval)

        is McpClientActionDecision.Rejected -> writeDecision(session, decision.approval)

        is McpClientActionDecision.ExecuteUnsuspend -> unsuspend(session, decision.approval)
            .flatMap { writeDecision(session, decision.approval) }

        is McpClientActionDecision.ExecuteBulkRevoke -> {
            val client = decision.approval.action.clientId
            session.createNativeQuery<Any>(EXPIRE_PENDING_REQUESTS).setParameter("client", client).executeUpdate()
                .flatMap {
                    session.createNativeQuery<Array<Any?>>(BULK_REVOKE)
                        .setParameter("client", client)
                        .setParameter("reason", McpRevocationReason.CLIENT_BULK_REVOKE.wire)
                        .resultList
                }
                .flatMap { rows -> closeRevoked(session, rows, McpRevocationReason.CLIENT_BULK_REVOKE) }
                .flatMap { writeDecision(session, decision.approval) }
        }
    }

    private fun unsuspend(session: Mutiny.Session, approval: McpClientActionApproval): Uni<Void> {
        val at = requireNotNull(approval.executedAt) { "an executed approval carries its execution time" }
        return session.createNativeQuery<Any>(UNSUSPEND)
            .setParameter("client", approval.action.clientId)
            .setParameter("actor", requireNotNull(approval.decidedBy))
            .setParameter("reason", approval.action.reasonCode.name)
            .setParameter("at", at)
            .setParameter("expected", approval.expectedSuspensionRevision)
            .resultList
            .flatMap { rows ->
                val revision = rows.firstOrNull()?.let { (it as Number).toLong() }
                    ?: return@flatMap Uni.createFrom().failure<Void>(
                        McpOperatorConflict("suspension of ${approval.action.clientId} changed since the proposal"),
                    )
                lifecycle.persist(
                    session,
                    listOf(
                        McpClientUnsuspended(approval.action.clientId, revision, approval.action.reasonCode.name, at),
                    ),
                )
            }
    }

    private fun writeDecision(
        session: Mutiny.Session,
        approval: McpClientActionApproval,
    ): Uni<McpClientActionApproval> = session.createNativeQuery<Any>(UPDATE_DECISION)
        .setParameter("id", approval.id)
        .setParameter("state", approval.state.name)
        .setParameter("decidedBy", approval.decidedBy)
        .setParameter("decidedAt", approval.decidedAt)
        .setParameter("decisionReason", approval.decisionReason)
        .setParameter("executedAt", approval.executedAt)
        .executeUpdate()
        .replaceWith(approval)

    override suspend fun listReviews(state: BreakGlassReviewState?, limit: Int): List<BreakGlassReview> =
        Panache.withSession {
            Panache.getSession().flatMap { session ->
                val filter = if (state == null) "" else " WHERE state = :state"
                val query = session.createNativeQuery<Array<Any?>>(
                    "$SELECT_REVIEW$filter ORDER BY due_at ASC LIMIT :limit",
                )
                    .setParameter("limit", limit)
                (if (state == null) query else query.setParameter("state", state.name)).resultList
            }
        }.awaitSuspending().map { reviewOf(it) }

    override suspend fun closeReview(id: UUID, close: (BreakGlassReview) -> BreakGlassReview): BreakGlassReview? =
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Array<Any?>>("$SELECT_REVIEW WHERE id = :id FOR UPDATE")
                    .setParameter("id", id)
                    .resultList
                    .flatMap { rows ->
                        val current = rows.firstOrNull()?.let { reviewOf(it) }
                            ?: return@flatMap Uni.createFrom().nullItem<BreakGlassReview>()
                        val closed = close(current)
                        session.createNativeQuery<Any>(CLOSE_REVIEW)
                            .setParameter("id", id)
                            .setParameter("state", closed.state.name)
                            .setParameter("closedBy", closed.closedBy)
                            .setParameter("closedAt", closed.closedAt)
                            .executeUpdate()
                            .flatMap {
                                lifecycle.persist(
                                    session,
                                    listOf(
                                        McpOperatorActionRecorded(
                                            operation = "delegation.mcpBreakglassReview.close",
                                            actor = requireNotNull(closed.closedBy),
                                            clientId = closed.clientId,
                                            connectionId = null,
                                            approvalId = null,
                                            reviewId = closed.id,
                                            reasonCode = null,
                                            outcome = closed.state.name,
                                            occurredAt = requireNotNull(closed.closedAt),
                                        ),
                                    ),
                                )
                            }
                            .replaceWith(closed)
                    }
            }
        }.awaitSuspending()

    override suspend fun clientAggregates(): List<McpClientAggregate> =
        pool.query(CLIENT_AGGREGATES).execute().awaitSuspending().map { row ->
            McpClientAggregate(
                clientId = row.getString("client_id"),
                activeConnections = row.getLong("active_connections"),
                activeGrants = row.getLong("active_grants"),
                connectedParties = row.getLong("connected_parties"),
                revokedLast30Days = row.getLong("revoked_30d"),
                lastConnectedAt = row.getOffsetDateTime("last_connected_at"),
                suspension = row.getString("state")?.let { row.suspension() },
            )
        }

    override suspend fun connectionsForParty(partyId: UUID): List<McpOperatorConnectionView> {
        val rows = pool.preparedQuery(PARTY_CONNECTIONS).execute(Tuple.of(partyId)).awaitSuspending().toList()
        return rows.groupBy { it.getUUID("connection_id") }.map { (connectionId, group) ->
            val first = group.first()
            McpOperatorConnectionView(
                connectionId = connectionId,
                partyId = first.getUUID("party_id"),
                clientId = first.getString("client_id"),
                status = first.getString("status"),
                hosted = first.getString("par_jkt") == null,
                activatedAt = first.getOffsetDateTime("activated_at"),
                expiresAt = first.getOffsetDateTime("grant_valid_until"),
                revokedAt = first.getOffsetDateTime("revoked_at"),
                revokedReasonCode = first.getString("revoked_reason_code"),
                revokedByKind = first.getString("revoked_by_kind"),
                jktRef = jktRefs.refOf(first.getString("par_jkt")),
                grants = group.filter { it.getUUID("grant_id") != null }.map { g ->
                    McpOperatorGrantView(
                        grantId = g.getUUID("grant_id"),
                        resourceType = g.getString("resource_type"),
                        resourceId = g.getUUID("resource_id"),
                        status = g.getString("grant_status"),
                        capabilities = g.getString("caps").orEmpty().split(',').filter { it.isNotBlank() }.toSet(),
                        validTo = g.getOffsetDateTime("valid_to"),
                    )
                },
            )
        }
    }

    @Suppress("MagicNumber") // positional columns of the suspension SELECT, in order
    private fun readSuspension(
        session: Mutiny.Session,
        clientId: String,
        lock: Boolean = false,
    ): Uni<McpClientSuspension?> = session.createNativeQuery<Array<Any?>>(
        "SELECT client_id, state, revision, changed_by, reason_code, ${ts("changed_at")} " +
            "FROM mcp_client_suspensions WHERE client_id = :client" + if (lock) " FOR UPDATE" else "",
    ).setParameter("client", clientId).resultList.map { rows ->
        rows.firstOrNull()?.let {
            McpClientSuspension(
                clientId = it[0] as String,
                state = McpClientSuspensionState.valueOf(it[1] as String),
                revision = (it[2] as Number).toLong(),
                changedBy = it[3] as String,
                reasonCode = McpOperatorReasonCode.valueOf(it[4] as String),
                changedAt = Instant.parse(it[5] as String),
            )
        }
    }

    private fun proposeOperation(approval: McpClientActionApproval): String =
        "delegation.mcpClient${approval.action.operation.auditVerb()}.propose"

    /**
     * Serialises every write that decides whether [clientId] may hold connections or move money: the
     * kill switch, a bulk revoke and connect activation take this transaction-scoped advisory lock
     * EXCLUSIVE; proposal approval takes it SHARED. Lock order: (approval row, for decide) → client
     * lock → suspension row; proposal paths: client lock → proposal row. Nothing takes the client lock
     * after a suspension or proposal row, so no cycle is possible.
     */
    private fun lockClient(session: Mutiny.Session, clientId: String): Uni<Any> =
        session.createNativeQuery<Any>(LOCK_CLIENT).setParameter("key", McpClientLock.key(clientId)).singleResult

    private fun insertReview(session: Mutiny.Session, review: BreakGlassReview): Uni<Int> =
        session.createNativeQuery<Any>(INSERT_REVIEW)
            .setParameter("id", review.id)
            .setParameter("client", review.clientId)
            .setParameter("revision", review.suspensionRevision)
            .setParameter("openedBy", review.openedBy)
            .setParameter("openedAt", review.openedAt)
            .setParameter("dueAt", review.dueAt)
            .executeUpdate()

    private fun approvalBy(
        session: Mutiny.Session,
        predicate: String,
        name: String,
        value: Any,
        lock: Boolean,
    ): Uni<McpClientActionApproval?> = session
        .createNativeQuery<Array<Any?>>("$SELECT_APPROVAL WHERE $predicate" + if (lock) " FOR UPDATE" else "")
        .setParameter(name, value)
        .resultList
        .map { rows -> rows.firstOrNull()?.let { approvalOf(it) } }

    @Suppress("MagicNumber") // positional columns of SELECT_APPROVAL, in order
    private fun approvalOf(r: Array<Any?>): McpClientActionApproval = McpClientActionApproval(
        id = r[0] as UUID,
        action = McpClientAction(
            clientId = r[1] as String,
            operation = McpClientActionOperation.valueOf(r[2] as String),
            reasonCode = McpOperatorReasonCode.valueOf(r[3] as String),
        ),
        requestKey = r[4] as String,
        proposedBy = r[5] as String,
        proposedAt = Instant.parse(r[6] as String),
        expectedSuspensionRevision = (r[7] as? Number)?.toLong(),
        state = ProposalState.valueOf(r[8] as String),
        decidedBy = r[9] as? String,
        decidedAt = (r[10] as? String)?.let(Instant::parse),
        decisionReason = r[11] as? String,
        executedAt = (r[12] as? String)?.let(Instant::parse),
    )

    @Suppress("MagicNumber") // positional columns of SELECT_REVIEW, in order
    private fun reviewOf(r: Array<Any?>): BreakGlassReview = BreakGlassReview(
        id = r[0] as UUID,
        clientId = r[1] as String,
        suspensionRevision = (r[2] as Number).toLong(),
        openedBy = r[3] as String,
        openedAt = Instant.parse(r[4] as String),
        dueAt = Instant.parse(r[5] as String),
        state = BreakGlassReviewState.valueOf(r[6] as String),
        closedBy = r[7] as? String,
        closedAt = (r[8] as? String)?.let(Instant::parse),
    )

    private fun Row.suspension(): McpClientSuspension = McpClientSuspension(
        clientId = getString("client_id"),
        state = McpClientSuspensionState.valueOf(getString("state")),
        revision = getLong("revision"),
        changedBy = getString("changed_by"),
        reasonCode = McpOperatorReasonCode.valueOf(getString("reason_code")),
        changedAt = getOffsetDateTime("changed_at").toInstant(),
    )

    private companion object {
        fun ts(column: String) = "to_char($column AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')"

        const val LOCK_CLIENT = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS l"

        // A bulk revoke also closes the client's connect ceremonies still in flight: a request not
        // yet activated can then never activate. A fresh connect, with fresh consent, still can.
        // Activation requires expires_at > now, so this closes the ceremony. GREATEST keeps the V40
        // CHECK staged_at < expires_at true for a ceremony staged in this same instant.
        const val EXPIRE_PENDING_REQUESTS = """
            UPDATE mcp_connect_requests
            SET expires_at = GREATEST(statement_timestamp(), staged_at + INTERVAL '1 microsecond')
            WHERE client_id = :client AND connection_id IS NULL AND expires_at > statement_timestamp()
        """

        const val IS_SUSPENDED = "SELECT 1 FROM mcp_client_suspensions WHERE client_id = $1 AND state = 'SUSPENDED'"
        const val FIND_SUSPENSION = "SELECT * FROM mcp_client_suspensions WHERE client_id = $1"

        // Inserts or flips ACTIVE -> SUSPENDED. No row back means it was already suspended: a second
        // concurrent stop opens no second review and emits no second event.
        const val SUSPEND = """
            INSERT INTO mcp_client_suspensions AS s (client_id, state, revision, changed_by, reason_code, changed_at)
            VALUES (:client, 'SUSPENDED', 1, :actor, :reason, :at)
            ON CONFLICT (client_id) DO UPDATE
                SET state = 'SUSPENDED', revision = s.revision + 1, changed_by = EXCLUDED.changed_by,
                    reason_code = EXCLUDED.reason_code, changed_at = EXCLUDED.changed_at
                WHERE s.state = 'ACTIVE'
            RETURNING revision
        """
        const val UNSUSPEND = """
            UPDATE mcp_client_suspensions
            SET state = 'ACTIVE', revision = revision + 1, changed_by = :actor, reason_code = :reason, changed_at = :at
            WHERE client_id = :client AND state = 'SUSPENDED' AND revision = :expected
            RETURNING revision
        """
        const val INSERT_REVIEW = """
            INSERT INTO mcp_breakglass_reviews (id, client_id, suspension_revision, opened_by, opened_at, due_at, state)
            VALUES (:id, :client, :revision, :openedBy, :openedAt, :dueAt, 'OPEN')
        """
        const val CLOSE_REVIEW = """
            UPDATE mcp_breakglass_reviews SET state = :state, closed_by = :closedBy, closed_at = :closedAt
            WHERE id = :id AND state = 'OPEN'
        """
        val SELECT_REVIEW = "SELECT id, client_id, suspension_revision, opened_by, ${ts("opened_at")}, " +
            "${ts("due_at")}, state, closed_by, ${ts("closed_at")} FROM mcp_breakglass_reviews"

        const val CONNECTION_CLIENT = "SELECT client_id FROM mcp_connect_requests WHERE connection_id = :connection"
        const val OPERATOR_REVOKE = """
            WITH revoked AS (
                UPDATE mcp_connect_requests
                SET revoked_at = statement_timestamp(), revoked_reason_code = :reason, revoked_by_kind = 'OPERATOR'
                WHERE connection_id = :connection AND revoked_at IS NULL
                RETURNING connection_id, revoked_at
            ), grants AS (
                UPDATE delegation_grants AS g
                SET status = 'REVOKED', closed_at = r.revoked_at, updated_at = r.revoked_at,
                    closed_reason = 'MCP connection revoked by the bank'
                FROM revoked AS r
                WHERE g.mcp_connection_id = r.connection_id AND g.status IN ('ACTIVE', 'SUSPENDED')
                RETURNING g.id, r.revoked_at
            )
            SELECT g.id, to_char(g.revoked_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') FROM grants AS g
        """

        // Every open connection of the client, plus any MCP_CLIENT grant of it not bound to a connection.
        const val BULK_REVOKE = """
            WITH revoked AS (
                UPDATE mcp_connect_requests
                SET revoked_at = statement_timestamp(), revoked_reason_code = :reason, revoked_by_kind = 'OPERATOR'
                WHERE client_id = :client AND connection_id IS NOT NULL AND revoked_at IS NULL
                RETURNING connection_id, revoked_at
            ), connected AS (
                UPDATE delegation_grants AS g
                SET status = 'REVOKED', closed_at = r.revoked_at, updated_at = r.revoked_at,
                    closed_reason = 'MCP client access revoked by the bank'
                FROM revoked AS r
                WHERE g.mcp_connection_id = r.connection_id AND g.status IN ('ACTIVE', 'SUSPENDED')
                RETURNING g.id, r.revoked_at
            ), unbound AS (
                UPDATE delegation_grants AS g
                SET status = 'REVOKED', closed_at = statement_timestamp(), updated_at = statement_timestamp(),
                    closed_reason = 'MCP client access revoked by the bank'
                WHERE g.grantee_type = 'MCP_CLIENT' AND g.grantee_client_id = :client
                  AND g.mcp_connection_id IS NULL AND g.status IN ('ACTIVE', 'SUSPENDED')
                RETURNING g.id, g.closed_at AS revoked_at
            )
            SELECT x.id, to_char(x.revoked_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
            FROM (SELECT * FROM connected UNION ALL SELECT * FROM unbound) AS x
        """

        const val INSERT_APPROVAL = """
            INSERT INTO mcp_client_action_approvals
                (id, client_id, operation, reason_code, request_key, proposed_by, proposed_at,
                 expected_suspension_revision, state)
            VALUES (:id, :client, :operation, :reason, :requestKey, :proposedBy, :proposedAt,
                    :expectedRevision, 'PROPOSED')
            ON CONFLICT (proposed_by, request_key) DO NOTHING
        """
        val SELECT_APPROVAL = "SELECT id, client_id, operation, reason_code, request_key, proposed_by, " +
            "${ts("proposed_at")}, expected_suspension_revision, state, decided_by, ${ts("decided_at")}, " +
            "decision_reason, ${ts("executed_at")} FROM mcp_client_action_approvals"
        const val UPDATE_DECISION = """
            UPDATE mcp_client_action_approvals
            SET state = :state, decided_by = :decidedBy, decided_at = :decidedAt,
                decision_reason = :decisionReason, executed_at = :executedAt
            WHERE id = :id AND state = 'PROPOSED'
        """

        // Counts only. A client appears once it has a connection or a suspension row.
        const val CLIENT_AGGREGATES = """
            WITH clients AS (
                SELECT client_id FROM mcp_connect_requests WHERE connection_id IS NOT NULL
                UNION SELECT client_id FROM mcp_client_suspensions
            ), conn AS (
                SELECT r.client_id,
                       count(*) FILTER (WHERE r.revoked_at IS NULL AND r.grant_valid_until > statement_timestamp())
                           AS active_connections,
                       count(DISTINCT r.party_id) FILTER (WHERE r.revoked_at IS NULL
                           AND r.grant_valid_until > statement_timestamp()) AS connected_parties,
                       count(*) FILTER (WHERE r.revoked_at > statement_timestamp() - interval '30 days') AS revoked_30d,
                       max(r.activated_at) AS last_connected_at
                FROM mcp_connect_requests AS r WHERE r.connection_id IS NOT NULL GROUP BY r.client_id
            ), grants AS (
                SELECT g.grantee_client_id AS client_id, count(*) AS active_grants
                FROM delegation_grants AS g
                WHERE g.grantee_type = 'MCP_CLIENT' AND g.status = 'ACTIVE'
                  AND (g.valid_to IS NULL OR g.valid_to > statement_timestamp())
                GROUP BY g.grantee_client_id
            )
            SELECT c.client_id,
                   coalesce(conn.active_connections, 0) AS active_connections,
                   coalesce(grants.active_grants, 0) AS active_grants,
                   coalesce(conn.connected_parties, 0) AS connected_parties,
                   coalesce(conn.revoked_30d, 0) AS revoked_30d,
                   conn.last_connected_at,
                   s.state, s.revision, s.changed_by, s.reason_code, s.changed_at
            FROM clients AS c
            LEFT JOIN conn ON conn.client_id = c.client_id
            LEFT JOIN grants ON grants.client_id = c.client_id
            LEFT JOIN mcp_client_suspensions AS s ON s.client_id = c.client_id
            ORDER BY c.client_id
        """

        const val PARTY_CONNECTIONS = """
            SELECT r.connection_id, r.party_id, r.client_id, r.par_jkt, r.activated_at, r.grant_valid_until,
                   r.revoked_at, r.revoked_reason_code, r.revoked_by_kind,
                   CASE WHEN r.revoked_at IS NOT NULL THEN 'REVOKED'
                        WHEN r.grant_valid_until <= statement_timestamp() THEN 'EXPIRED'
                        ELSE 'ACTIVE' END AS status,
                   g.id AS grant_id, g.resource_type, g.resource_id, g.status AS grant_status, g.valid_to,
                   (SELECT string_agg(c.capability, ',' ORDER BY c.capability)
                      FROM delegation_capabilities AS c WHERE c.grant_id = g.id) AS caps
            FROM mcp_connect_requests AS r
            LEFT JOIN delegation_grants AS g ON g.mcp_connection_id = r.connection_id
            WHERE r.party_id = $1 AND r.connection_id IS NOT NULL
            ORDER BY r.activated_at DESC, r.connection_id, g.id
            LIMIT 500
        """
    }
}
