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
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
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
    fun `V23 to V30 preserves exact replay but fences first consumption`() {
        val schema = "v23_replay_${UUID.randomUUID().toString().replace("-", "")}"
        migrate(schema, "23")
        val fixture = HistoricalPermits()
        inSchema(schema) { db ->
            seedHistoricalPermits(db, fixture)
        }
        migrate(schema, "30")
        inSchema(schema) { db ->
            assertEquals(fixture.consumedAt.toInstant(), db.consume(fixture.consumed, fixture.revision)?.toInstant())
            val pendingReceipt = db.consume(fixture.pending, fixture.revision)
            assertNull(pendingReceipt, "first consumption must require an approved country pack")
            assertNull(
                db.scalar("SELECT consumed_at FROM passport_account_permits WHERE id = ?", fixture.pending.permit),
            )
        }
    }

    @Test
    fun `an expired approved pack does not admit first consumption`() {
        val schema = "v29_expired_${UUID.randomUUID().toString().replace("-", "")}"
        val from = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val until = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val fixture = seededAtV29(schema, from, until)
        inSchema(schema) { db ->
            db.insertApprovedPack(fixture)
            assertNull(db.consume(fixture.pending, fixture.revision), "an expired pack must not admit")
            assertNull(
                db.scalar("SELECT consumed_at FROM passport_account_permits WHERE id = ?", fixture.pending.permit),
            )
        }
    }

    @Test
    fun `a not yet effective approved pack does not admit first consumption`() {
        val schema = "v29_future_${UUID.randomUUID().toString().replace("-", "")}"
        val from = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val fixture = seededAtV29(schema, from)
        inSchema(schema) { db ->
            db.insertApprovedPack(fixture)
            assertNull(db.consume(fixture.pending, fixture.revision), "a future pack must not admit")
        }
    }

    @Test
    fun `an approved pack admits only inside its validity window`() {
        val schema = "v29_window_${UUID.randomUUID().toString().replace("-", "")}"
        val from = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val until = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val fixture = seededAtV29(schema, from, until)
        inSchema(schema) { db ->
            db.insertApprovedPack(fixture)
            assertEquals(false, db.scopeAt(fixture, "CURRENT_TIMESTAMP - interval '2 days'"), "before effectiveFrom")
            assertEquals(false, db.scopeAt(fixture, "CURRENT_TIMESTAMP + interval '2 days'"), "after effectiveUntil")
            db.createStatement().use {
                it.execute("SELECT set_config('openbank.catalog.verified_country_pack', '', false)")
            }
            assertEquals(
                false,
                db.scopeAt(fixture, "CURRENT_TIMESTAMP"),
                "V30 refuses scope without the verified-pack capability",
            )
            assertNull(
                db.consume(fixture.pending, fixture.revision),
                "V30 refuses first consumption without the capability",
            )
            db.prepareStatement("SELECT set_config('openbank.catalog.verified_country_pack', ?, false)").use {
                it.setObject(1, fixture.pack.digest)
                it.executeQuery().use { result -> check(result.next()) }
            }
            assertEquals(true, db.scopeAt(fixture, "CURRENT_TIMESTAMP"), "inside the window")
            assertNotNull(db.consume(fixture.pending, fixture.revision), "control: an effective pack admits")
            val tamper = runCatching {
                db.prepareStatement(
                    "UPDATE country_pack_manifests SET effective_until = NULL WHERE digest = ?",
                ).use { statement ->
                    statement.setObject(1, fixture.pack.digest)
                    statement.executeUpdate()
                }
            }.exceptionOrNull()
            assertEquals(
                "23514",
                generateSequence(tamper) { it.cause }.filterIsInstance<java.sql.SQLException>().firstOrNull()?.sqlState,
                "the validity window is immutable",
            )
        }
    }

    @Test
    fun `V29 refuses an approved manifest without verified signature evidence`() {
        val schema = "v29_unsigned_${UUID.randomUUID().toString().replace("-", "")}"
        val fixture = seededAtV29(schema)
        val refusal = inSchema(schema) { db -> runCatching { db.insertLegacyApprovedPack(fixture) } }
        assertEquals(true, refusal.isFailure, "an unsigned approved manifest must be rejected")
        assertEquals(
            true,
            refusal.exceptionOrNull()?.message?.contains("country_pack_manifest_signature_required") == true,
            "the signature evidence CHECK must reject the row, not a missing migration column",
        )
    }

    /** Permits predate V29 (its insert fence would refuse them), exactly as in production history. */
    private fun seededAtV29(
        schema: String,
        effectiveFrom: Instant = Instant.parse("2026-01-01T00:00:00Z"),
        effectiveUntil: Instant? = null,
    ): HistoricalPermits {
        migrate(schema, "23")
        val fixture = HistoricalPermits(effectiveFrom = effectiveFrom, effectiveUntil = effectiveUntil)
        inSchema(schema) { db -> seedHistoricalPermits(db, fixture) }
        migrate(schema, "30")
        return fixture
    }

    private fun Connection.insertApprovedPack(fixture: HistoricalPermits) {
        execute(
            """
            INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id,
                channel, customer_segment, digest, snapshot, effective_from, effective_until, proposed_by,
                approved_by, approved_at, approved_snapshot_hash, signature_key_id, signature_algorithm,
                signature_value, signing_input_profile, pack_references_verified)
            VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP,
                encode(public.digest(convert_to(?, 'UTF8'), 'sha256'), 'hex'), ?, ?, ?, ?, TRUE)
            """.trimIndent(),
            UUID.randomUUID(),
            fixture.bank,
            fixture.establishment,
            fixture.offering,
            fixture.pack.digest,
            fixture.pack.snapshot,
            fixture.pack.manifest.envelope.effectiveFrom.atOffset(ZoneOffset.UTC),
            fixture.pack.manifest.envelope.effectiveUntil?.atOffset(ZoneOffset.UTC),
            fixture.maker,
            fixture.checker,
            fixture.pack.snapshot,
            fixture.pack.manifest.signature!!.keyId,
            fixture.pack.manifest.signature!!.algorithm,
            fixture.pack.manifest.signature!!.value,
            fixture.pack.manifest.signature!!.signingInputProfile,
        )
        verifyStoredCountryPack(this, fixture.pack.digest)
    }

    private fun Connection.insertLegacyApprovedPack(fixture: HistoricalPermits) = execute(
        """
        INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id,
            channel, customer_segment, digest, snapshot, effective_from, effective_until, proposed_by,
            approved_by, approved_at, approved_snapshot_hash, pack_references_verified)
        VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, ?, CURRENT_TIMESTAMP - interval '1 day', NULL,
            ?, ?, CURRENT_TIMESTAMP, encode(public.digest(convert_to(?, 'UTF8'), 'sha256'), 'hex'), TRUE)
        """.trimIndent(),
        UUID.randomUUID(), fixture.bank, fixture.establishment, fixture.offering, fixture.pack.digest,
        fixture.pack.snapshot, fixture.maker, fixture.checker, fixture.pack.snapshot,
    )

    private fun Connection.scopeAt(fixture: HistoricalPermits, at: String): Any? = scalar(
        "SELECT approved_country_pack_scope(?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, $at)",
        fixture.bank,
        fixture.establishment,
        fixture.offering,
        fixture.pack.digest,
    )

    /** Pooled connections are shared with every other test: always hand them back on the default path. */
    private fun <T> inSchema(schema: String, block: (Connection) -> T): T = dataSource.connection.use { db ->
        db.createStatement().use { it.execute("SET search_path TO $schema") }
        try {
            block(db)
        } finally {
            db.createStatement().use { it.execute("RESET search_path") }
        }
    }

    private fun migrate(schema: String, target: String) {
        val flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
            .locations("classpath:db/migration").target(target).load()
        flyway.migrate()
    }

    @Suppress("LongMethod") // one linear fixture: each statement seeds one row
    private fun seedHistoricalPermits(db: Connection, fixture: HistoricalPermits) {
        // A fresh Flyway schema has no boot-seeded schema registry; copy the one row this fixture needs.
        db.createStatement().use {
            it.execute(
                "INSERT INTO catalog_schemas SELECT * FROM public.catalog_schemas " +
                    "WHERE schema_id = 'org.openbank.banking.legacy-product' ON CONFLICT DO NOTHING",
            )
        }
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
            fixture.pack.digest,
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
        val effectiveFrom: Instant = Instant.parse("2026-01-01T00:00:00Z"),
        val effectiveUntil: Instant? = null,
        val specification: UUID = UUID.randomUUID(),
        val offering: UUID = UUID.randomUUID(),
        val revision: UUID = UUID.randomUUID(),
        val grant: UUID = UUID.randomUUID(),
        val bank: UUID = UUID.randomUUID(),
        val establishment: UUID = UUID.randomUUID(),
        val maker: UUID = UUID.randomUUID(),
        val checker: UUID = UUID.randomUUID(),
        val pack: CanonicalCountryPackFixture = canonicalCountryPack(
            CountryPackFixtureScope(bank, establishment, offering = offering),
            effectiveFrom = effectiveFrom,
            effectiveUntil = effectiveUntil,
        ),
        val consumed: HistoricalPermit = HistoricalPermit(),
        val pending: HistoricalPermit = HistoricalPermit(),
        val consumedAt: OffsetDateTime = OffsetDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS),
    )

    private companion object {
        val HASH = "a".repeat(64)
    }
}
