// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/** ADR-0394 D6 / V23: the offering axes are reference data and the home rule has no literal. */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
class PassportOfferingAxesMigrationTest {
    @Inject
    lateinit var dataSource: DataSource

    @ParameterizedTest
    @CsvSource(
        // host, home, mode, arrangement, programme: each row breaks exactly one V23 rule
        "CZ,CZ,FOS,DIRECT,false",
        "SK,SK,BRANCH,DIRECT,false",
        "SK,CZ,HOME,DIRECT,false",
        "SK,CZ,SUBSIDIARY,DIRECT,false",
        "SK,CZ,FOS,RESELLER,false",
        "SK,CZ,FOS,,true",
        "sk,CZ,FOS,DIRECT,false",
    )
    fun `a grant that breaks an offering axis is refused`(
        host: String,
        home: String,
        mode: String,
        arrangement: String?,
        programme: Boolean,
    ) {
        dataSource.connection.use { db ->
            val offering = db.seedOffering()
            val refused = runCatching {
                db.insertGrant(offering, host, home, mode, arrangement, if (programme) UUID.randomUUID() else null)
            }
            assertTrue(refused.exceptionOrNull() is SQLException, "expected refusal, got $refused")
        }
    }

    @Test
    fun `the old writer still creates a Czech direct grant during rollout`() {
        dataSource.connection.use { db ->
            val offering = db.seedOffering()
            val id = UUID.randomUUID()
            db.update(
                """
                INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                    channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, effective_from, effective_until)
                VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'synthetic-proof', ?,
                    CURRENT_TIMESTAMP - interval '1 day', CURRENT_TIMESTAMP + interval '1 day')
                """.trimIndent(),
                id,
                UUID.randomUUID(),
                UUID.randomUUID(),
                offering,
                HASH,
                UUID.randomUUID(),
            )
            assertEquals("CZ", db.scalar("SELECT home_country FROM passport_grants WHERE id = ?", id))
            assertEquals("DIRECT", db.scalar("SELECT distribution_arrangement FROM passport_grants WHERE id = ?", id))
            assertNull(db.scalar("SELECT programme_id FROM passport_grants WHERE id = ?", id))
        }
    }

    @Test
    fun `a programme grant into any host other than home is admitted and its scope is immutable`() {
        dataSource.connection.use { db ->
            val offering = db.seedOffering()
            val grant = db.insertGrant(offering, "DE", "CZ", "FOS", "TIED_AGENT", UUID.randomUUID())
            assertEquals(
                "TIED_AGENT",
                db.scalar("SELECT distribution_arrangement FROM passport_grants WHERE id = ?", grant),
            )
            val direct = db.insertGrant(offering, "CZ", "SK", "BRANCH", "DIRECT", null)
            assertNull(db.scalar("SELECT programme_id FROM passport_grants WHERE id = ?", direct))
            val rewritten = runCatching {
                db.prepareStatement("UPDATE passport_grants SET programme_id = ? WHERE id = ?").use {
                    it.setObject(1, UUID.randomUUID())
                    it.setObject(2, grant)
                    it.executeUpdate()
                }
            }
            assertTrue(rewritten.exceptionOrNull() is SQLException, "programme must be immutable, got $rewritten")
        }
    }

    @Test
    fun `a permit inherits the distribution of its grant`() {
        dataSource.connection.use { db ->
            val offering = db.seedOffering()
            val programme = UUID.randomUUID()
            val pack = canonicalCountryPack(
                CountryPackFixtureScope(
                    bank = UUID.randomUUID(),
                    establishment = UUID.randomUUID(),
                    offering = offering,
                ),
            )
            val grant = db.insertGrant(offering, "SK", "CZ", "FOS", "EMBEDDED_PARTNER", programme, pack)
            db.seedApprovedCountryPack(grant)
            val permit = UUID.randomUUID()
            db.prepareStatement(
                """
                INSERT INTO passport_account_permits (id, grant_id, operation, operation_id, party_id,
                    product_revision_id, binding_digest, expires_at, distribution_arrangement, programme_id)
                SELECT ?, ?, 'OPEN', ?, ?, r.id, ?, CURRENT_TIMESTAMP + interval '1 hour', 'DIRECT', NULL
                    FROM catalog_revisions r WHERE r.offering_id = ?
                """.trimIndent(),
            ).use {
                it.setObject(1, permit)
                it.setObject(2, grant)
                it.setObject(3, UUID.randomUUID())
                it.setObject(4, UUID.randomUUID())
                it.setString(5, HASH)
                it.setObject(6, offering)
                assertEquals(1, it.executeUpdate())
            }
            assertEquals(
                "EMBEDDED_PARTNER",
                db.scalar("SELECT distribution_arrangement FROM passport_account_permits WHERE id = ?", permit),
            )
            assertEquals(programme, db.scalar("SELECT programme_id FROM passport_account_permits WHERE id = ?", permit))

            for ((column, value) in listOf<Pair<String, Any?>>(
                "distribution_arrangement" to "DIRECT",
                "programme_id" to UUID.randomUUID(),
                "programme_id" to null,
            )) {
                val rewritten = runCatching {
                    db.prepareStatement("UPDATE passport_account_permits SET $column = ? WHERE id = ?").use {
                        it.setObject(1, value)
                        it.setObject(2, permit)
                        it.executeUpdate()
                    }
                }
                assertTrue(rewritten.exceptionOrNull() is SQLException, "$column must be immutable, got $rewritten")
            }
            db.prepareStatement(
                "UPDATE passport_account_permits SET expires_at = expires_at + interval '1 minute' WHERE id = ?",
            ).use {
                it.setObject(1, permit)
                assertEquals(1, it.executeUpdate())
            }
            assertEquals(programme, db.scalar("SELECT programme_id FROM passport_account_permits WHERE id = ?", permit))
        }
    }

    @Test
    fun `the reference data is exactly the ADR-0394 vocabulary`() {
        dataSource.connection.use { db ->
            assertEquals(listOf("BRANCH", "FOS", "HOME"), db.list("SELECT code FROM operating_models ORDER BY code"))
            assertEquals(
                listOf("CREDIT_INTERMEDIARY", "DIRECT", "EMBEDDED_PARTNER", "TIED_AGENT", "WHITE_LABEL"),
                db.list("SELECT code FROM distribution_arrangements ORDER BY code"),
            )
        }
    }

    private fun Connection.seedOffering(): UUID {
        val specification = UUID.randomUUID()
        val offering = UUID.randomUUID()
        update(
            """
            INSERT INTO catalog_specifications (id, code, schema_id, schema_version, created_at)
            SELECT ?, ?, schema_id, schema_version, CURRENT_TIMESTAMP FROM catalog_schemas
                WHERE schema_id = 'org.openbank.banking.legacy-product' ORDER BY schema_version DESC LIMIT 1
            """.trimIndent(),
            specification,
            "SPEC_$specification",
        )
        update(
            "INSERT INTO catalog_offerings (id, specification_id, code, market) VALUES (?, ?, ?, '{}'::jsonb)",
            offering,
            specification,
            "OFFER_$offering",
        )
        update(
            """
            INSERT INTO catalog_revisions (id, offering_id, revision_no, schema_id, schema_version,
                state, content, content_hash, effective_from, maker_id, checker_id, created_at, updated_at)
            SELECT ?, ?, 1, schema_id, schema_version, 'PUBLISHED', '{}', ?, CURRENT_TIMESTAMP - interval '1 day',
                'synthetic_maker', 'synthetic_checker', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                FROM catalog_specifications WHERE id = ?
            """.trimIndent(),
            UUID.randomUUID(),
            offering,
            "1".repeat(HASH_LENGTH),
            specification,
        )
        return offering
    }

    @Suppress("LongParameterList")
    private fun Connection.insertGrant(
        offering: UUID,
        host: String,
        home: String,
        mode: String,
        arrangement: String?,
        programme: UUID?,
        pack: CanonicalCountryPackFixture? = null,
    ): UUID {
        val id = UUID.randomUUID()
        prepareStatement(
            """
            INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id, channel,
                customer_segment, pack_set_digest, evidence_ref, proposed_by, effective_from, effective_until,
                home_country, distribution_arrangement, programme_id)
            VALUES (?, ?, ?, ?, ?, ?, 'WEB', 'RETAIL', ?, 'synthetic-proof', ?,
                CURRENT_TIMESTAMP - interval '1 day', CURRENT_TIMESTAMP + interval '1 day', ?, ?, ?)
            """.trimIndent(),
        ).use {
            it.setObject(1, id)
            it.setObject(2, pack?.manifest?.market?.bankId ?: UUID.randomUUID())
            it.setObject(3, pack?.manifest?.market?.establishmentId ?: UUID.randomUUID())
            it.setString(4, host)
            it.setString(5, mode)
            it.setObject(6, offering)
            it.setString(7, pack?.digest ?: HASH)
            it.setObject(8, UUID.randomUUID())
            it.setString(9, home)
            it.setString(10, arrangement)
            it.setObject(11, programme)
            assertEquals(1, it.executeUpdate())
        }
        return id
    }

    private fun Connection.seedApprovedCountryPack(grant: UUID) {
        prepareStatement(
            "SELECT bank_id, establishment_id, host_country, mode, offering_id, proposed_by FROM passport_grants WHERE id = ?",
        ).use { statement ->
            statement.setObject(1, grant)
            statement.executeQuery().use {
                check(it.next())
                val scope = CountryPackFixtureScope(
                    bank = it.getObject("bank_id", UUID::class.java),
                    establishment = it.getObject("establishment_id", UUID::class.java),
                    country = it.getString("host_country").trim(),
                    mode = it.getString("mode"),
                    offering = it.getObject("offering_id", UUID::class.java),
                )
                val pack = canonicalCountryPack(scope)
                insertApprovedCountryPack(
                    this,
                    UUID.randomUUID(),
                    pack,
                    it.getObject("proposed_by", UUID::class.java),
                )
            }
        }
    }

    private fun Connection.update(sql: String, vararg values: Any) = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        assertEquals(1, statement.executeUpdate())
    }

    private fun Connection.scalar(sql: String, value: Any): Any? = prepareStatement(sql).use { statement ->
        statement.setObject(1, value)
        statement.executeQuery().use { result ->
            check(result.next())
            result.getObject(1)
        }
    }

    private fun Connection.list(sql: String): List<String> = prepareStatement(sql).use { statement ->
        statement.executeQuery().use { result -> buildList { while (result.next()) add(result.getString(1)) } }
    }

    private companion object {
        const val HASH_LENGTH = 64
        val HASH = "a".repeat(HASH_LENGTH)
    }
}
