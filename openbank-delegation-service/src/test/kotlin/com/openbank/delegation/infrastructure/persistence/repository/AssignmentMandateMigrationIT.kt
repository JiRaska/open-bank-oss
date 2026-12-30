// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.delegation.application.port.out.StatutoryDelegationRuleReader
import com.openbank.delegation.application.usecase.AssignmentStep
import com.openbank.delegation.application.usecase.JointAssignmentAuthority
import com.openbank.delegation.application.usecase.LiveReceivablesGrant
import com.openbank.delegation.application.usecase.RetainedAssignmentAuthority
import com.openbank.delegation.domain.model.StatutoryDelegationRule
import com.openbank.delegation.integration.DelegationOutboxHeadOfLineIT
import com.openbank.delegation.it.PostgresTestResource
import com.openbank.libs.audit.decision.InputDigest
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** PostgreSQL returns JSONB keys in a different order than an object mapper does. Exercise the exact projection. */
class AssignmentMandateMigrationIT {
    // PostgreSQL jsonb stores Jackson epoch timestamps as numbers and drops Instant nanoseconds.
    // Quarkus writes dates as ISO-8601, so the retained snapshot must use that same encoding.
    private val mapper = jacksonObjectMapper()
        .findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val business = UUID.randomUUID()
    private val ceremony = UUID.randomUUID()
    private val revision = UUID.randomUUID()
    private val document = UUID.randomUUID()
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
        withRegister { db ->
            retain(db)
            assertNull(read(db))
            reserve(db, 1, first, "a")
            val result = requireNotNull(read(db))
            assertEquals(rule, result.rule)
            assertEquals(listOf(first, second), result.signers)
            assertEquals(revision, result.revision)
            assertEquals("a".repeat(64), result.operationBinding)
            revoke(db)
            assertNull(read(db))
        }
    }

    @Test
    fun `the second signer must wait for bank evidence and receive a separate reservation`() {
        withRegister { db ->
            retain(db)
            val one = reserve(db, 1, first, "a")
            assertEquals(one, read(db)?.step?.challenge)
            checkOnlyNext(db, first, second, "a".repeat(64), one)
            val scope = AssignmentEvidenceKey(
                business,
                ceremony,
                revision,
                first,
                one,
                document,
                "e".repeat(64),
                "a".repeat(64),
            )
            assertNull(evidence(db, scope))
            val firstEvidence = receipt(db, 1, one, "1")
            assertEquals(firstEvidence, evidence(db, scope))
            assertNull(read(db))
            val two = reserve(db, 2, second, "b")
            val pending = requireNotNull(read(db))
            assertEquals(listOf(first), pending.approvedPrefix)
            assertEquals(two, pending.step?.challenge)
            assertEquals(document, pending.step?.document)
            assertEquals("b".repeat(64), pending.operationBinding)
            checkOnlyNext(db, second, first, pending.operationBinding, two)

            val wrongStep = assertThrows(SQLException::class.java) { receipt(db, 2, one, "2") }
            assertEquals("23505", wrongStep.sqlState)
            assertEquals(two, read(db)?.step?.challenge)
            assertNull(evidence(db, scope.copy(actor = second, challenge = two, operationBinding = "b".repeat(64))))
            val secondEvidence = receipt(db, 2, two, "2")
            val next = scope.copy(actor = second, challenge = two, operationBinding = "b".repeat(64))
            assertEquals(secondEvidence, evidence(db, next))
            assertEquals(firstEvidence, evidence(db, scope))
            wrongEvidence(next).forEach { assertNull(evidence(db, it)) }
            assertNull(read(db))
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM assignment_signature_receipts").use { rows ->
                    check(rows.next())
                    assertEquals(2, rows.getInt(1))
                }
            }
        }
    }

    @Test
    fun `revocation prevents a second signature but preserves reconciliation of the first`() {
        withRegister { db ->
            retain(db)
            val one = reserve(db, 1, first, "a")
            val scope = AssignmentEvidenceKey(
                business,
                ceremony,
                revision,
                first,
                one,
                document,
                "e".repeat(64),
                "a".repeat(64),
            )
            val proof = receipt(db, 1, one, "1")
            val two = reserve(db, 2, second, "b")
            checkOnlyNext(db, second, first, "b".repeat(64), two)
            revoke(db)
            assertNull(read(db))
            assertThrows(SQLException::class.java) { receipt(db, 2, two, "2") }
            assertNull(read(db))
            assertEquals(proof, evidence(db, scope))
            assertNull(evidence(db, scope.copy(actor = second, challenge = two, operationBinding = "b".repeat(64))))
        }
    }

    @Test
    fun `assignment evidence tables refuse TRUNCATE`() {
        withRegister { db ->
            retain(db)
            val one = reserve(db, 1, first, "a")
            receipt(db, 1, one, "1")
            db.createStatement().use { statement ->
                for (table in listOf(
                    "assignment_signature_receipts",
                    "assignment_signature_steps",
                    "assignment_mandates",
                )) {
                    val refused = assertThrows(SQLException::class.java) {
                        statement.execute("TRUNCATE $table CASCADE")
                    }
                    assertEquals("23514", refused.sqlState)
                    check(refused.message?.contains("Immutable assignment evidence") == true)
                }
                statement.executeQuery("SELECT count(*) FROM assignment_signature_receipts").use { rows ->
                    check(rows.next())
                    assertEquals(1, rows.getInt(1))
                }
            }
        }
    }

    /** Reuse the JDBC fixtures but let Hibernate Reactive bind every production parameter itself. */
    internal fun checkRetainedProof(db: Connection, find: (AssignmentEvidenceKey) -> UUID?) {
        retain(db)
        val one = reserve(db, 1, first, "a")
        receipt(db, 1, one, "1")
        val two = reserve(db, 2, second, "b")
        val key = AssignmentEvidenceKey(
            business,
            ceremony,
            revision,
            second,
            two,
            document,
            "e".repeat(64),
            "b".repeat(64),
        )
        assertNull(find(key))
        val proof = receipt(db, 2, two, "2")
        assertNull(read(db))
        assertEquals(proof, find(key))
        revoke(db)
        assertNull(read(db))
        assertEquals(proof, find(key))
        wrongEvidence(key).forEach { assertNull(find(it)) }
    }

    private fun withRegister(scenario: (Connection) -> Unit) {
        PostgreSQLContainer("postgres:18.6-alpine").use { pg ->
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
                db.installAssignmentSchema()
                scenario(db)
            }
        }
    }

    private fun revoke(db: Connection) {
        db.prepareStatement("UPDATE assignment_mandates SET revoked_at=clock_timestamp() WHERE ceremony_id=?").use {
            it.setObject(1, ceremony)
            assertEquals(1, it.executeUpdate())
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
            it.setObject(4, document)
            it.setString(5, mapper.writeValueAsString(rule))
            it.setArray(6, db.createArrayOf("uuid", arrayOf(first, second)))
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun reserve(db: Connection, position: Int, actor: UUID, binding: String): UUID {
        val challenge = UUID.randomUUID()
        val sql = """
            INSERT INTO assignment_signature_steps (
                ceremony_id, business_id, revision, agreement_binding, position_no, signer_id, challenge_id, operation_binding
            ) VALUES (?, ?, ?, repeat('f',64), ?, ?, ?, ?)
        """.trimIndent()
        db.prepareStatement(sql).use {
            it.setObject(1, ceremony)
            it.setObject(2, business)
            it.setObject(3, revision)
            it.setInt(4, position)
            it.setObject(5, actor)
            it.setObject(6, challenge)
            it.setString(7, binding.repeat(64))
            assertEquals(1, it.executeUpdate())
        }
        return challenge
    }

    private fun receipt(db: Connection, position: Int, challenge: UUID, artifact: String): UUID {
        val retained = UUID.randomUUID()
        val sql = """
            INSERT INTO assignment_signature_receipts (
                ceremony_id, business_id, revision, operation_binding, position_no, signer_id, challenge_id,
                document_receipt_id, signed_at, document_id, original_sha256, signed_artifact_sha256
            )
            SELECT s.ceremony_id, s.business_id, s.revision, s.operation_binding, s.position_no, s.signer_id, ?,
                   ?, clock_timestamp(), m.document_id, m.original_sha256, ?
              FROM assignment_signature_steps s JOIN assignment_mandates m USING (ceremony_id)
             WHERE s.ceremony_id = ? AND s.position_no = ?
        """.trimIndent()
        db.prepareStatement(sql).use {
            it.setObject(1, challenge)
            it.setObject(2, retained)
            it.setString(3, artifact.repeat(64))
            it.setObject(4, ceremony)
            it.setInt(5, position)
            assertEquals(1, it.executeUpdate())
        }
        return retained
    }

    private fun evidence(db: Connection, key: AssignmentEvidenceKey): UUID? {
        val sql = ASSIGNMENT_PROOF.replace(Regex(":[a-z]+"), "?")
        return db.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, key.business)
            stmt.setObject(2, key.ceremony)
            stmt.setObject(3, key.revision)
            stmt.setObject(4, key.actor)
            stmt.setObject(5, key.challenge)
            stmt.setObject(6, key.document)
            stmt.setString(7, key.originalSha256)
            stmt.setString(8, key.operationBinding)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return null
                val id = rows.getObject(1, UUID::class.java)
                check(!rows.next())
                id
            }
        }
    }

    private fun wrongEvidence(key: AssignmentEvidenceKey) = listOf(
        key.copy(business = UUID.randomUUID()),
        key.copy(ceremony = UUID.randomUUID()),
        key.copy(revision = UUID.randomUUID()),
        key.copy(actor = first),
        key.copy(challenge = UUID.randomUUID()),
        key.copy(document = UUID.randomUUID()),
        key.copy(originalSha256 = "4".repeat(64)),
        key.copy(operationBinding = "a".repeat(64)),
    )

    /** Synthetic business evidence. The decision still comes from the actual PostgreSQL projection. */
    private fun authority(db: Connection): JointAssignmentAuthority {
        val grants = LiveReceivablesGrant { firm, id -> read(db, firm, id) }
        val rules = object : StatutoryDelegationRuleReader {
            override suspend fun current(principalPartyId: UUID) = rule.takeIf { principalPartyId == business }
        }
        return JointAssignmentAuthority(grants, rules, Clock.systemUTC())
    }

    private fun checkOnlyNext(db: Connection, actor: UUID, other: UUID, binding: String, challenge: UUID) {
        val authority = authority(db)
        val step = AssignmentStep(document, "e".repeat(64), "f".repeat(64), challenge)
        runBlocking {
            assertNotNull(authority.forSigning(actor, business, ceremony, binding, step))
            assertNull(authority.forSigning(other, business, ceremony, binding, step))
            assertNull(
                authority.forSigning(actor, business, ceremony, binding, step.copy(challenge = UUID.randomUUID())),
            )
        }
    }

    private fun read(db: Connection, firm: UUID = business, id: UUID = ceremony): RetainedAssignmentAuthority? =
        db.prepareStatement(ACTIVE_ASSIGNMENT.replace(":business", "?").replace(":ceremony", "?")).use { stmt ->
            stmt.setObject(1, firm)
            stmt.setObject(2, id)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return null
                val result = decodeGrant(mapper, rows.getString(1), firm, id)
                check(!rows.next())
                result
            }
        }
}

/** Flyway owns this test database. Exercise the exact Panache query and UUID result mapping. */
@QuarkusTest
@QuarkusTestResource(DelegationOutboxHeadOfLineIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class AssignmentEvidenceLookupIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    fun `only the retained bank request can recover the completed signers receipt`() {
        val lookup = AssignmentEvidenceLookup()
        dataSource.connection.use { db ->
            AssignmentMandateMigrationIT().checkRetainedProof(db) { key ->
                VertxContextSupport.subscribeAndAwait {
                    uni(CoroutineScope(Dispatchers.Unconfined)) { lookup.find(key) }
                }
            }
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
