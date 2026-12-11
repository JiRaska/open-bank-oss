// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
class CountryPackConsumptionMigrationTest {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    fun `V23 to V24 preserves exact replay but fences first consumption`() {
        val schema = "v23_replay_${UUID.randomUUID().toString().replace("-", "")}"
        migrate(schema, "23")
        val fixture = HistoricalPermits()
        dataSource.connection.use { db ->
            db.createStatement().use { it.execute("SET search_path TO $schema") }
            seedHistoricalPermits(db, fixture)
        }
        migrate(schema, "24")
        dataSource.connection.use { db ->
            db.createStatement().use { it.execute("SET search_path TO $schema") }
            assertEquals(fixture.consumedAt, db.consume(fixture.consumed, fixture.revision))
            val pendingReceipt = db.consume(fixture.pending, fixture.revision)
            assertNull(pendingReceipt, "first consumption must require an approved country pack")
            assertNull(db.scalar("SELECT consumed_at FROM passport_account_permits WHERE id = ?", fixture.pending.permit))
        }
    }

    private fun migrate(schema: String, target: String) {
        val flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
            .locations("classpath:db/migration").target(target).load()
        flyway.migrate()
    }

    private fun seedHistoricalPermits(db: Connection, fixture: HistoricalPermits) {
        db.execute(
            """
            INSERT INTO catalog_specifications (id, code, schema_id, schema_version, created_at)
            SELECT ?, 'HISTORICAL_REPLAY', schema_id, schema_version, CURRENT_TIMESTAMP FROM catalog_schemas
                WHERE schema_id = 'org.openbank.banking.legacy-product' ORDER BY schema_version DESC LIMIT 1
            """.trimIndent(),
            fixture.specification,
        )
        db.execute(
            "INSERT INTO catalog_offerings (id, specification_id, code, market) VALUES (?, ?, 'HISTORICAL_REPLAY', '{}')",
            fixture.offering,
            fixture.specification,
        )
        db.execute(
            """
            INSERT INTO catalog_revisions (id, offering_id, revision_no, schema_id, schema_version, state, content,
                content_hash, effective_from, maker_id, checker_id, created_at, updated_at)
            SELECT ?, ?, 1, schema_id, schema_version, 'PUBLISHED', '{}', ?, CURRENT_TIMESTAMP - interval '1 day',
                'historical-maker', 'historical-checker', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                FROM catalog_specifications WHERE id = ?
            """.trimIndent(),
            fixture.revision,
            fixture.offering,
            HASH,
            fixture.specification,
        )
        db.execute(
            """
            INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, approved_by, approved_at,
                approval_reason, effective_from, effective_until)
            VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'historical-proof', ?, ?, CURRENT_TIMESTAMP,
                'historical approval', CURRENT_TIMESTAMP - interval '1 day', CURRENT_TIMESTAMP + interval '1 day')
            """.trimIndent(),
            fixture.grant,
            fixture.bank,
            fixture.establishment,
            fixture.offering,
            HASH,
            fixture.maker,
            fixture.checker,
        )
        listOf(fixture.consumed, fixture.pending).forEach { permit ->
            db.execute(
                """
                INSERT INTO passport_account_permits (id, grant_id, operation, operation_id, party_id,
                    product_revision_id, binding_digest, expires_at, consumed_at)
                VALUES (?, ?, 'OPEN', ?, ?, ?, ?, CURRENT_TIMESTAMP + interval '1 hour', ?)
                """.trimIndent(),
                permit.permit,
                fixture.grant,
                permit.operation,
                permit.party,
                fixture.revision,
                HASH,
                if (permit == fixture.consumed) fixture.consumedAt else null,
            )
        }
    }

    private fun Connection.consume(permit: HistoricalPermit, revision: UUID): OffsetDateTime? = prepareStatement(
        "SELECT consume_passport_account_permit(?, 'OPEN', ?, ?, ?, ?)",
    ).use { statement ->
        listOf(permit.permit, permit.operation, permit.party, revision, HASH).forEachIndexed { index, value ->
            statement.setObject(index + 1, value)
        }
        statement.executeQuery().use {
            check(it.next())
            it.getObject(1, OffsetDateTime::class.java)
        }
    }

    private fun Connection.scalar(sql: String, vararg values: Any?): Any? = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use {
            check(it.next())
            it.getObject(1)
        }
    }

    private fun Connection.execute(sql: String, vararg values: Any?) = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        assertEquals(1, statement.executeUpdate())
    }

    private data class HistoricalPermit(
        val permit: UUID = UUID.randomUUID(),
        val operation: UUID = UUID.randomUUID(),
        val party: UUID = UUID.randomUUID(),
    )

    private data class HistoricalPermits(
        val specification: UUID = UUID.randomUUID(),
        val offering: UUID = UUID.randomUUID(),
        val revision: UUID = UUID.randomUUID(),
        val grant: UUID = UUID.randomUUID(),
        val bank: UUID = UUID.randomUUID(),
        val establishment: UUID = UUID.randomUUID(),
        val maker: UUID = UUID.randomUUID(),
        val checker: UUID = UUID.randomUUID(),
        val consumed: HistoricalPermit = HistoricalPermit(),
        val pending: HistoricalPermit = HistoricalPermit(),
        val consumedAt: OffsetDateTime = OffsetDateTime.now().minusMinutes(1),
    )

    private companion object {
        val HASH = "a".repeat(64)
    }
}
