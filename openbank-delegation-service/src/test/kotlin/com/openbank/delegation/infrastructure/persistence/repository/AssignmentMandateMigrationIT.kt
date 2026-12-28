// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.delegation.application.usecase.RetainedAssignmentAuthority
import com.openbank.delegation.domain.model.StatutoryDelegationRule
import com.openbank.libs.audit.decision.InputDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/** PostgreSQL returns JSONB keys in a different order than an object mapper does. Exercise the exact projection. */
class AssignmentMandateMigrationIT {
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
    private val business = UUID.randomUUID()
    private val ceremony = UUID.randomUUID()
    private val revision = UUID.randomUUID()
    private val first = UUID.randomUUID()
    private val second = UUID.randomUUID()
    private val rule = StatutoryDelegationRule(
        business,
        UUID.randomUUID(),
        UUID.randomUUID(),
        InputDigest.sha256(mapOf("case" to "fixture")),
        listOf(first, second).associateWith { UUID.randomUUID() },
        Instant.now().plusSeconds(120),
    )

    @Test
    fun `mandate and current bank reservation must both exist in the same PostgreSQL snapshot`() {
        PostgreSQLContainer("postgres:18.6-alpine").use { pg ->
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
                db.installAssignmentSchema()
                retain(db)
                assertNull(read(db))
                reserve(db)
                val result = requireNotNull(read(db))
                assertEquals(rule, result.rule)
                assertEquals(listOf(first, second), result.signers)
                assertEquals(revision, result.revision)
                assertEquals("a".repeat(64), result.operationBinding)
                db.prepareStatement(
                    "UPDATE assignment_mandates SET revoked_at=clock_timestamp() WHERE ceremony_id=?",
                ).use {
                    it.setObject(1, ceremony)
                    assertEquals(1, it.executeUpdate())
                }
                assertNull(read(db))
            }
        }
    }

    private fun retain(db: Connection) {
        val insert = """
            INSERT INTO assignment_mandates (
                ceremony_id, business_id, revision, agreement_binding, document_id, original_sha256,
                rule_snapshot, signers, valid_from, valid_until
            ) VALUES (?, ?, ?, repeat('f',64), ?, repeat('e',64), CAST(? AS jsonb), ?, now(), now()+interval '1 minute')
        """.trimIndent()
        db.prepareStatement(insert).use {
            it.setObject(1, ceremony)
            it.setObject(2, business)
            it.setObject(3, revision)
            it.setObject(4, UUID.randomUUID())
            it.setString(5, mapper.writeValueAsString(rule))
            it.setArray(6, db.createArrayOf("uuid", arrayOf(first, second)))
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun reserve(db: Connection) {
        val sql = """
            INSERT INTO assignment_signature_steps (
                ceremony_id, business_id, revision, agreement_binding, position_no, signer_id, challenge_id, operation_binding
            ) VALUES (?, ?, ?, repeat('f',64), 1, ?, ?, repeat('a',64))
        """.trimIndent()
        db.prepareStatement(sql).use {
            it.setObject(1, ceremony)
            it.setObject(2, business)
            it.setObject(3, revision)
            it.setObject(4, first)
            it.setObject(5, UUID.randomUUID())
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun read(db: Connection): RetainedAssignmentAuthority? =
        db.prepareStatement(ACTIVE_ASSIGNMENT.replace(":business", "?").replace(":ceremony", "?")).use { stmt ->
            stmt.setObject(1, business)
            stmt.setObject(2, ceremony)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return null
                val result = decodeGrant(mapper, rows.getString(1), business, ceremony)
                check(!rows.next())
                result
            }
        }
}

internal fun Connection.installAssignmentSchema() {
    createStatement().use { stmt ->
        for (file in listOf("V68__assignment_mandates.sql", "V69__assignment_mandate_deadline.sql")) {
            stmt.execute(
                requireNotNull(AssignmentMandateMigrationIT::class.java.getResource("/db/migration/$file")).readText(),
            )
        }
    }
}
