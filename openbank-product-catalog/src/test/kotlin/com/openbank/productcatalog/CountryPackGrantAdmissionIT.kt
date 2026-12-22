// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@QuarkusTestResource(CountryPackSigningTestResource::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class CountryPackGrantAdmissionIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = "country-pack-maker", roles = ["CATALOG_SCOPE_AUTHOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "person_id", value = MAKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:author"),
        ],
    )
    @Order(1)
    fun `maker proposes a nanosecond envelope through REST`() {
        val offering = seedOffering()
        val scope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = offering)
        val pack = canonicalCountryPack(
            scope,
            effectiveFrom = Instant.parse("2026-06-01T12:00:00.123456789Z"),
            effectiveUntil = Instant.parse("2027-12-01T12:00:00.123457500Z"),
        )
        nanosScope = scope
        nanosPack = pack
        val created = given().contentType("application/json").body(pack.request())
            .post("/api/v2/country-pack-manifests").then().statusCode(201).extract().jsonPath()
        nanosManifestId = UUID.fromString(created.getString("manifestId"))
        assertEquals(pack.digest, created.getString("digest"))
    }

    @Test
    @TestSecurity(user = "country-pack-checker", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "person_id", value = CHECKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:publish"),
        ],
    )
    @Order(2)
    fun `checker approval stores the nanosecond REST envelope as rounded microseconds`() {
        val id = requireNotNull(nanosManifestId) { "nanosecond REST proposal must run first" }
        val pack = requireNotNull(nanosPack) { "nanosecond REST proposal must run first" }
        given().contentType("application/json").body(mapOf("digest" to pack.digest))
            .post("/api/v2/country-pack-manifests/$id/approve").then().statusCode(204)
        dataSource.connection.use { db ->
            assertEquals(
                Instant.parse("2026-06-01T12:00:00.123457Z"),
                storedInstant(db, "effective_from", id),
            )
            assertEquals(
                Instant.parse("2027-12-01T12:00:00.123458Z"),
                storedInstant(db, "effective_until", id),
            )
            assertTrue(verifyStoredCountryPack(db, pack.digest))
        }
    }

    @Test
    @TestSecurity(user = "country-pack-maker", roles = ["CATALOG_SCOPE_AUTHOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "person_id", value = MAKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:author"),
        ],
    )
    @Order(3)
    fun `grant proposal REST admits a nanosecond pack written through REST`() {
        val scope = requireNotNull(nanosScope) { "nanosecond REST proposal must run first" }
        val pack = requireNotNull(nanosPack) { "nanosecond REST proposal must run first" }
        given().contentType("application/json").body(grantBody(scope, pack.digest))
            .post("/api/v2/passport-grants").then().statusCode(201)
    }

    @Test
    @TestSecurity(user = "country-pack-maker", roles = ["CATALOG_SCOPE_AUTHOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "person_id", value = MAKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:author"),
        ],
    )
    fun `grant proposal REST refuses a digest approved for another market scope`() {
        val approvedScope = CountryPackFixtureScope(
            UUID.randomUUID(),
            UUID.randomUUID(),
            offering = seedOffering(),
        )
        val approvedPack = canonicalCountryPack(approvedScope)
        val otherScope = approvedScope.copy(bank = UUID.randomUUID(), offering = seedOffering())
        dataSource.connection.use { db ->
            insertApprovedCountryPack(db, UUID.randomUUID(), approvedPack, staff(MAKER), checker = staff(CHECKER))
        }
        given().contentType("application/json").body(grantBody(otherScope, approvedPack.digest))
            .post("/api/v2/passport-grants").then().statusCode(409)
        given().contentType("application/json").body(grantBody(approvedScope, approvedPack.digest))
            .post("/api/v2/passport-grants").then().statusCode(201)
    }

    private fun storedInstant(db: Connection, column: String, id: UUID): Instant = db.prepareStatement(
        "SELECT $column FROM country_pack_manifests WHERE id = ?",
    ).use { statement ->
        statement.setObject(1, id)
        statement.executeQuery().use { result ->
            check(result.next())
            result.getTimestamp(1).toInstant()
        }
    }

    private fun grantBody(scope: CountryPackFixtureScope, digest: String) = mapOf(
        "bankId" to scope.bank,
        "establishmentId" to scope.establishment,
        "hostCountry" to scope.country,
        "mode" to scope.mode,
        "offeringId" to scope.offering,
        "channel" to scope.channel,
        "customerSegment" to scope.segment,
        "packSetDigest" to digest,
        "evidenceRef" to "grant-rest-proof",
        "effectiveFrom" to Instant.now().minusSeconds(60).toString(),
        "effectiveUntil" to Instant.now().plusSeconds(86_400).toString(),
    )

    private fun seedOffering(): UUID {
        val specification = UUID.randomUUID()
        val offeringId = UUID.randomUUID()
        val revision = UUID.randomUUID()
        dataSource.connection.use { db ->
            db.prepareStatement(
                """
                INSERT INTO catalog_specifications (id, code, schema_id, schema_version, created_at)
                SELECT ?, ?, schema_id, schema_version, CURRENT_TIMESTAMP FROM catalog_schemas
                    WHERE schema_id = 'org.openbank.banking.legacy-product' ORDER BY schema_version DESC LIMIT 1
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, specification)
                statement.setObject(2, "COUNTRY_PACK_$specification")
                assertEquals(1, statement.executeUpdate())
            }
            db.prepareStatement(
                "INSERT INTO catalog_offerings(id, specification_id, code, market) VALUES (?, ?, ?, ?::jsonb)",
            ).use { statement ->
                statement.setObject(1, offeringId)
                statement.setObject(2, specification)
                statement.setObject(3, "COUNTRY_PACK_$offeringId")
                statement.setObject(4, """{"countries":["SK"]}""")
                assertEquals(1, statement.executeUpdate())
            }
            db.prepareStatement(
                """
                INSERT INTO catalog_revisions (id, offering_id, revision_no, schema_id, schema_version, state,
                    content, content_hash, effective_from, maker_id, checker_id, created_at, updated_at)
                SELECT ?, ?, 1, schema_id, schema_version, 'PUBLISHED', '{}', ?, CURRENT_TIMESTAMP - interval '1 day',
                    'country-pack-maker', 'country-pack-checker', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                    FROM catalog_specifications WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, revision)
                statement.setObject(2, offeringId)
                statement.setObject(3, "1".repeat(64))
                statement.setObject(4, specification)
                assertEquals(1, statement.executeUpdate())
            }
        }
        return offeringId
    }

    private companion object {
        const val MAKER = "country-pack-maker-person"
        const val CHECKER = "country-pack-checker-person"
        var nanosScope: CountryPackFixtureScope? = null
        var nanosPack: CanonicalCountryPackFixture? = null
        var nanosManifestId: UUID? = null

        fun staff(person: String): UUID = UUID.nameUUIDFromBytes("passport-staff:$person".toByteArray(Charsets.UTF_8))
    }
}
