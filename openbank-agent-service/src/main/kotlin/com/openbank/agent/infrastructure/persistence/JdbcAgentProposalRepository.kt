// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.infrastructure.persistence

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.agent.application.port.out.AgentProposalRepository
import com.openbank.agent.domain.proposal.AgentProposal
import com.openbank.agent.domain.proposal.ProposalState
import jakarta.enterprise.context.ApplicationScoped
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Plain Agroal JDBC adapter for [AgentProposalRepository] (`agent_proposal`, V1 migration).
 *
 * Deliberately NOT Hibernate/Panache: this service depends on openbank-libs, which ships Hibernate
 * *Reactive* Panache entities (outbox, four-eyes). Pulling in Hibernate ORM here makes the ORM
 * JpaJandexScavenger try to register those reactive entities and fail. The synchronous MCP `call()`
 * path also cannot drive reactive Panache — so sync, immediate-consistency CRUD it is.
 */
@ApplicationScoped
class JdbcAgentProposalRepository(private val dataSource: DataSource, private val objectMapper: ObjectMapper) :
    AgentProposalRepository {

    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun insert(proposal: AgentProposal) {
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                INSERT INTO agent_proposal
                  (id, title, rationale, suggested_action, proposed_by, proposed_at, state, model_id, correlation_id, metadata)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, proposal.id)
                ps.setString(2, proposal.title)
                ps.setString(3, proposal.rationale)
                ps.setString(4, proposal.suggestedAction)
                ps.setString(5, proposal.proposedBy)
                ps.setTimestamp(6, Timestamp.from(proposal.proposedAt))
                ps.setString(7, proposal.state.name)
                ps.setString(8, proposal.modelId)
                ps.setString(9, proposal.correlationId)
                ps.setObject(10, objectMapper.writeValueAsString(proposal.metadata), Types.OTHER)
                ps.executeUpdate()
            }
        }
    }

    override fun findById(id: UUID): AgentProposal? = dataSource.connection.use { c ->
        c.prepareStatement("SELECT * FROM agent_proposal WHERE id = ?").use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> rs.firstOrNull { it.toProposal() } }
        }
    }

    override fun listPending(agentId: String?): List<AgentProposal> = query(
        "SELECT * FROM agent_proposal WHERE state = 'PROPOSED'" +
            (if (agentId != null) " AND proposed_by = ?" else "") +
            " ORDER BY proposed_at DESC",
        agentId,
    )

    override fun listAll(limit: Int, agentId: String?): List<AgentProposal> = query(
        "SELECT * FROM agent_proposal" +
            (if (agentId != null) " WHERE proposed_by = ?" else "") +
            " ORDER BY proposed_at DESC LIMIT ${limit.coerceIn(1, MAX_PAGE)}",
        agentId,
    )

    /**
     * The `WHERE … AND state = 'PROPOSED'` guard runs in the same statement as the update, so two
     * concurrent decisions can never both win — the loser sees 0 updated rows.
     */
    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun compareAndSetDecision(
        id: UUID,
        newState: ProposalState,
        decidedBy: String,
        decidedAt: Instant,
        reason: String?,
    ): Boolean {
        val updated = dataSource.connection.use { c ->
            c.prepareStatement(
                """
                UPDATE agent_proposal
                   SET state = ?, decided_by = ?, decided_at = ?, decision_reason = ?
                 WHERE id = ? AND state = 'PROPOSED'
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, newState.name)
                ps.setString(2, decidedBy)
                ps.setTimestamp(3, Timestamp.from(decidedAt))
                ps.setString(4, reason)
                ps.setObject(5, id)
                ps.executeUpdate()
            }
        }
        return updated > 0
    }

    /**
     * `jsonb_exists` rather than the `?` operator, which JDBC reads as a placeholder. The guard and
     * the write are ONE statement, so of two concurrent callers exactly one updates a row; `||`
     * merges the key and leaves every other metadata key intact. A claim older than [staleBefore]
     * is treated as absent so a crashed caller cannot wedge the finding.
     */
    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun claimRouting(id: UUID, claimedAt: Instant, staleBefore: Instant): Boolean = dataSource.executeUpdate(
        """
        UPDATE agent_proposal
           SET metadata = COALESCE(metadata, '{}'::jsonb) || jsonb_build_object('routing_claimed_at', ?::text)
         WHERE id = ?
           AND NOT jsonb_exists(COALESCE(metadata, '{}'::jsonb), 'routed_at')
           AND (NOT jsonb_exists(COALESCE(metadata, '{}'::jsonb), 'routing_claimed_at')
                OR (metadata->>'routing_claimed_at')::timestamptz < ?)
        """.trimIndent(),
    ) { ps ->
        ps.setString(1, claimedAt.toString())
        ps.setObject(2, id)
        ps.setTimestamp(3, Timestamp.from(staleBefore))
    }

    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun markRouted(id: UUID, claimedAt: Instant, routedAt: Instant): Boolean = dataSource.executeUpdate(
        """
        UPDATE agent_proposal
           SET metadata = metadata || jsonb_build_object('routed_at', ?::text)
         WHERE id = ? AND metadata->>'routing_claimed_at' = ?
           AND NOT jsonb_exists(metadata, 'routed_at')
        """.trimIndent(),
    ) { ps ->
        ps.setString(1, routedAt.toString())
        ps.setObject(2, id)
        ps.setString(3, claimedAt.toString())
    }

    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun releaseRoutingClaim(id: UUID, claimedAt: Instant): Boolean = dataSource.executeUpdate(
        """
        UPDATE agent_proposal
           SET metadata = metadata - 'routing_claimed_at'
         WHERE id = ? AND metadata->>'routing_claimed_at' = ?
           AND NOT jsonb_exists(metadata, 'routed_at')
        """.trimIndent(),
    ) { ps ->
        ps.setObject(1, id)
        ps.setString(2, claimedAt.toString())
    }

    /** [agentId] binds to the sole '?' placeholder in [sql] (proposed_by), if the caller included one. */
    private fun query(sql: String, agentId: String? = null): List<AgentProposal> = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { ps ->
            agentId?.let { ps.setString(1, it) }
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toProposal()) }
            }
        }
    }

    private fun ResultSet.toProposal() = AgentProposal(
        id = getObject("id", UUID::class.java),
        title = getString("title"),
        rationale = getString("rationale"),
        suggestedAction = getString("suggested_action"),
        proposedBy = getString("proposed_by"),
        proposedAt = getTimestamp("proposed_at").toInstant(),
        state = ProposalState.valueOf(getString("state")),
        decidedBy = getString("decided_by"),
        decidedAt = getTimestamp("decided_at")?.toInstant(),
        decisionReason = getString("decision_reason"),
        modelId = getString("model_id"),
        correlationId = getString("correlation_id"),
        metadata = objectMapper.readValue(
            getString("metadata") ?: "{}",
            object : TypeReference<Map<String, String>>() {},
        ),
    )

    private companion object {
        const val MAX_PAGE = 200
    }
}

/** Runs one single-statement UPDATE and reports whether it changed a row (the compare-and-set outcome). */
private fun DataSource.executeUpdate(sql: String, bind: (PreparedStatement) -> Unit): Boolean = connection.use { c ->
    c.prepareStatement(sql).use { ps ->
        bind(ps)
        ps.executeUpdate()
    }
} > 0

private fun <T> ResultSet.firstOrNull(map: (ResultSet) -> T): T? = if (next()) map(this) else null
