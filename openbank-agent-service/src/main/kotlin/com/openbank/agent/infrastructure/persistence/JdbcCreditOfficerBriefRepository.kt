// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.agent.application.port.out.CreditOfficerBriefRepository
import com.openbank.agent.domain.credit.CreditOfficerBrief
import com.openbank.agent.domain.credit.CreditOfficerFeedback
import com.openbank.agent.domain.credit.FeedbackAction
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@ApplicationScoped
class JdbcCreditOfficerBriefRepository(private val dataSource: DataSource, private val objectMapper: ObjectMapper) :
    CreditOfficerBriefRepository {
    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun insert(record: CreditOfficerBrief) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO credit_officer_brief
                  (id, application_id, brief_json, dossier_hash, model_id, prompt_version, actor, created_at)
                VALUES (?, ?, ?::jsonb, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, record.id)
                statement.setObject(2, record.applicationId)
                statement.setString(3, objectMapper.writeValueAsString(record.brief))
                statement.setString(4, record.dossierHash)
                statement.setString(5, record.modelId)
                statement.setString(6, record.promptVersion)
                statement.setString(7, record.actor)
                statement.setTimestamp(8, Timestamp.from(record.createdAt))
                statement.executeUpdate()
            }
        }
    }

    override fun findById(id: UUID): CreditOfficerBrief? = findOne("b.id = ?", id)
    override fun findLatestByApplicationId(applicationId: UUID): CreditOfficerBrief? =
        findOne("b.application_id = ? ORDER BY b.created_at DESC, b.id DESC LIMIT 1", applicationId)

    private fun findOne(predicate: String, id: UUID): CreditOfficerBrief? = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT b.*, f.action AS history_action, f.edited_memo AS history_memo,
                   f.edit_distance AS history_distance, f.actor AS history_actor, f.created_at AS history_at
              FROM credit_officer_brief b
              LEFT JOIN LATERAL (
                  SELECT action, edited_memo, edit_distance, actor, created_at
                    FROM credit_officer_feedback
                   WHERE brief_id = b.id
                   ORDER BY created_at DESC, id DESC LIMIT 1
              ) f ON true
             WHERE $predicate
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { resultSet -> resultSet.toOptionalRecord(connection) }
        }
    }

    private fun ResultSet.toOptionalRecord(connection: java.sql.Connection): CreditOfficerBrief? {
        if (!next()) return null
        val briefId = getObject("id", UUID::class.java)
        return toRecord().copy(feedbackHistory = findHistory(connection, briefId))
    }

    private fun findHistory(connection: java.sql.Connection, briefId: UUID): List<CreditOfficerFeedback> =
        connection.prepareStatement(
            """
            SELECT id, brief_id, action, edited_memo, edit_distance, actor, created_at
              FROM credit_officer_feedback WHERE brief_id = ? ORDER BY created_at, id
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, briefId)
            statement.executeQuery().use { resultSet ->
                buildList {
                    while (resultSet.next()) {
                        add(
                            CreditOfficerFeedback(
                                id = resultSet.getObject("id", UUID::class.java),
                                briefId = resultSet.getObject("brief_id", UUID::class.java),
                                action = FeedbackAction.valueOf(resultSet.getString("action")),
                                editedMemo = resultSet.getString("edited_memo"),
                                editDistance = resultSet.getObject("edit_distance")?.let { (it as Number).toInt() },
                                actor = resultSet.getString("actor"),
                                createdAt = resultSet.getTimestamp("created_at").toInstant(),
                            ),
                        )
                    }
                }
            }
        }

    @Suppress("MagicNumber") // positional JDBC bind indexes
    override fun recordFeedback(
        id: UUID,
        action: FeedbackAction,
        editedMemo: String?,
        editDistance: Int?,
        actor: String,
        at: Instant,
    ): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            INSERT INTO credit_officer_feedback (id, brief_id, action, edited_memo, edit_distance, actor, created_at)
            SELECT ?, id, ?, ?, ?, ?, ? FROM credit_officer_brief WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, Ids.newId())
            statement.setString(2, action.name)
            statement.setString(3, editedMemo)
            if (editDistance == null) statement.setNull(4, Types.INTEGER) else statement.setInt(4, editDistance)
            statement.setString(5, actor)
            statement.setTimestamp(6, Timestamp.from(at))
            statement.setObject(7, id)
            statement.executeUpdate() > 0
        }
    }

    private fun ResultSet.toRecord() = CreditOfficerBrief(
        id = getObject("id", UUID::class.java), applicationId = getObject("application_id", UUID::class.java),
        brief = objectMapper.readValue(getString("brief_json")), dossierHash = getString("dossier_hash"),
        modelId = getString("model_id"), promptVersion = getString("prompt_version"), actor = getString("actor"),
        createdAt = getTimestamp("created_at").toInstant(),
        feedback = getString("history_action")?.let(FeedbackAction::valueOf), editedMemo = getString("history_memo"),
        editDistance = getObject("history_distance")?.let { (it as Number).toInt() },
        feedbackActor = getString("history_actor"),
        feedbackAt = getTimestamp("history_at")?.toInstant(),
    )
}
