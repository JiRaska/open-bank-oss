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
import org.hamcrest.CoreMatchers.containsString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
class CountryPackManifestIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    @Order(1)
    @TestSecurity(user = "country-pack-maker", roles = ["CATALOG_SCOPE_AUTHOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "person_id", value = MAKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:author"),
        ],
    )
    fun `maker proposes a typed canonical envelope and duplicate digest is a conflict`() {
        offering = seedOffering()
        scope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = offering)
        pack = canonicalCountryPack(scope)
        val created = given().contentType("application/json").body(pack.request())
            .post("/api/v2/country-pack-manifests").then().statusCode(201).extract().jsonPath()
        manifestId = UUID.fromString(created.getString("manifestId"))
        assertEquals(pack.digest, created.getString("digest"))
        assertEquals(pack.digest, digest())
        given().contentType("application/json").body(pack.request())
            .post("/api/v2/country-pack-manifests").then().statusCode(409)
    }

    @Test
    @Order(2)
    @TestSecurity(user = "country-pack-maker", roles = ["CATALOG_SCOPE_AUTHOR", "CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "person_id", value = MAKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:author catalog:publish"),
        ],
    )
    fun `maker cannot approve the proposal even with both catalogue roles`() {
        approve(manifestId, pack.digest).then().statusCode(409)
        assertEquals(false, approved())
    }

    @Test
    @Order(3)
    @TestSecurity(user = "country-pack-checker", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "person_id", value = CHECKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:publish"),
        ],
    )
    fun `checker pins the expected digest and reads back the approved snapshot`() {
        approve(manifestId, "f".repeat(64)).then().statusCode(409)
        approve(manifestId, pack.digest).then().statusCode(204)
        approve(manifestId, pack.digest).then().statusCode(409)
        val view = given().get("/api/v2/country-pack-manifests/$manifestId").then().statusCode(200).extract().jsonPath()
        assertEquals(pack.digest, view.getString("digest"))
        assertEquals(pack.snapshot, view.getString("snapshot"))
        assertEquals(true, view.getBoolean("approved"))
    }

    @Test
    @Order(4)
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
        ],
    )
    fun `approved pack admits the maker checker grant through the real account route`() {
        val grant = UUID.randomUUID()
        val party = UUID.randomUUID()
        val operation = UUID.randomUUID()
        dataSource.connection.use { db ->
            db.execute(
                """
                INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                    channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, effective_from, effective_until)
                VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'happy-path-proof', ?,
                    CURRENT_TIMESTAMP - interval '1 minute', CURRENT_TIMESTAMP + interval '1 day')
                """.trimIndent(),
                grant,
                scope.bank,
                scope.establishment,
                offering,
                pack.digest,
                staff(MAKER),
            )
            assertTrue(verifyStoredCountryPack(db, pack.digest))
            assertEquals(
                true,
                db.scalar("SELECT approve_passport_grant(?, ?, 'independent pack approval')", grant, staff(CHECKER)),
            )
            db.execute(
                "INSERT INTO passport_grant_subject_evidence(grant_id, party_id, evidence_ref, valid_until) " +
                    "VALUES (?, ?, 'happy-path-subject', CURRENT_TIMESTAMP + interval '1 hour')",
                grant,
                party,
            )
        }
        given().contentType("application/json").body(
            mapOf(
                "grantId" to grant,
                "operation" to "OPEN",
                "operationId" to operation,
                "partyId" to party,
                "revisionId" to revision,
                "binding" to "a".repeat(64),
            ),
        ).post("/api/v2/internal/passport-account-admissions").then().statusCode(204)
        dataSource.connection.use { db ->
            assertNotNull(
                db.scalar("SELECT consumed_at FROM passport_account_permits WHERE operation_id = ?", operation),
            )
        }
    }

    @Test
    @Order(5)
    @TestSecurity(user = "country-pack-checker", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "person_id", value = CHECKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:publish"),
        ],
    )
    fun `historical malformed pending and approved snapshots fail closed`() {
        val pending = UUID.randomUUID()
        val approved = UUID.randomUUID()
        // Distinct scopes, so each malformed row carries its own (unique) digest.
        val pendingPack = canonicalCountryPack(scope.copy(channel = "BRANCH_DESK"))
        val approvedPack = canonicalCountryPack(scope.copy(segment = "SME"))
        dataSource.connection.use { db ->
            insertApprovedCountryPack(db, pending, pendingPack, staff(MAKER), approved = false, snapshot = "{}")
            insertApprovedCountryPack(db, approved, approvedPack, staff(MAKER), snapshot = "{}")
            val immutable = runCatching {
                db.execute("UPDATE country_pack_manifests SET snapshot = ? WHERE id = ?", pendingPack.snapshot, pending)
            }.exceptionOrNull()
            assertEquals("23514", (immutable as? java.sql.SQLException)?.sqlState)
        }
        approve(pending, pendingPack.digest).then().statusCode(409)
        approve(approved, approvedPack.digest).then().statusCode(409)
    }

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `documented get route is served and missing snapshot is 404`() {
        given().`when`().get("/api/v2/country-pack-manifests/${UUID.randomUUID()}")
            .then().statusCode(404)
    }

    @Test
    fun `openapi publishes propose review and get contract`() {
        val spec = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/openapi.yaml"))
        assertTrue(spec.contains("version: 2.29.0"))
        listOf(
            "/api/v2/country-pack-manifests:",
            "/api/v2/country-pack-manifests/{manifestId}:",
            "/api/v2/country-pack-manifests/{manifestId}/approve:",
            "CountryPackManifestRequest:",
            "CountryPackApprovalRequest:",
            "CountryPackEnvelopeRequest:",
        ).forEach { assertTrue(spec.contains(it), it) }
    }

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `reader cannot propose a manifest`() {
        given().contentType("application/json").body("{}")
            .`when`().post("/api/v2/country-pack-manifests").then().statusCode(403).body(containsString(""))
    }

    @Test
    @Order(6)
    @TestSecurity(user = "country-pack-maker", roles = ["CATALOG_SCOPE_AUTHOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "person_id", value = MAKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:author"),
        ],
    )
    fun `unsigned bad-signature and unknown-pack proposals are refused`() {
        val unsigned = pack.request() + mapOf("signature" to null)
        val badSignature = pack.request().toMutableMap()
        val signature = (badSignature.getValue("signature") as Map<*, *>).toMutableMap()
        signature["value"] = "A".repeat(86) + "=="
        badSignature["signature"] = signature
        val unknown = pack.request() + mapOf(
            "packs" to listOf(mapOf("packId" to "unknown", "version" to "1", "envelopeHash" to "b".repeat(64))),
        )
        listOf(unsigned, badSignature, unknown).forEach { request ->
            given().contentType("application/json").body(request)
                .post("/api/v2/country-pack-manifests").then().statusCode(400)
        }
    }

    @Test
    @Order(7)
    @TestSecurity(user = "country-pack-checker", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "person_id", value = CHECKER), Claim(key = "amr", value = "mfa"),
            Claim(key = "scope", value = "catalog:publish"),
        ],
    )
    fun `approval rechecks domain ownership of every pack reference`() {
        val unknown = CanonicalCountryPackFixture(
            CountryPackTestSigning.sign(
                pack.manifest.copy(
                    packs = listOf(com.openbank.libs.market.PackReference("unknown", "1", "b".repeat(64))),
                ),
            ),
        )
        dataSource.connection.use {
            insertApprovedCountryPack(it, unknownProposal, unknown, staff(MAKER), approved = false)
        }
        approve(unknownProposal, unknown.digest).then().statusCode(409)
    }

    @Test
    @Order(8)
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
        ],
    )
    fun `approved self consistent forged packs cannot insert issue or first consume permits`() {
        offering = seedOffering()
        scope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = offering)
        pack = canonicalCountryPack(scope)
        listOf("MALFORMED", "DIGEST_SWAP", "BAD_SIGNATURE").forEach { kind ->
            val grant = UUID.randomUUID()
            val party = UUID.randomUUID()
            val operation = UUID.randomUUID()
            val forgedDigest = UUID.randomUUID().toString().replace("-", "").repeat(2)
            dataSource.connection.use { db ->
                db.execute(
                    """
                    INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                        channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, approved_by, approved_at,
                        approval_reason, effective_from, effective_until)
                    VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'forged-pack-proof', ?, ?,
                        CURRENT_TIMESTAMP, 'forged pack approval', CURRENT_TIMESTAMP - interval '1 minute',
                        CURRENT_TIMESTAMP + interval '1 day')
                    """.trimIndent(),
                    grant,
                    scope.bank,
                    scope.establishment,
                    offering,
                    forgedDigest,
                    staff(MAKER),
                    staff(CHECKER),
                )
                insertApprovedCountryPack(
                    db,
                    UUID.randomUUID(),
                    pack,
                    staff(MAKER),
                    checker = staff(CHECKER),
                    snapshot = if (kind == "MALFORMED") "{}" else pack.snapshot,
                    digest = forgedDigest,
                    signatureValue = if (kind ==
                        "BAD_SIGNATURE"
                    ) {
                        "A".repeat(86) + "=="
                    } else {
                        pack.manifest.signature!!.value
                    },
                )
                // SQL admission trusts stored columns. Kotlin verification is what refuses a forged pack
                // and withholds the V30 capability; a raw INSERT without that capability returns 0 even
                // for a valid pack, so the control test covers the positive path.
                assertEquals(
                    false,
                    verifyStoredCountryPack(db, forgedDigest),
                    "$kind must fail stored-pack verification",
                )
                assertForgedPermitInsertRefused(db, grant, operation, party, kind)
            }
            assertForgedAccountAdmissionRefused(grant, operation, party, kind)
        }
    }

    @Test
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
        ],
    )
    fun `a verified approved pack can insert a permit once the V30 capability is set`() {
        val controlOffering = seedOffering()
        val controlScope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = controlOffering)
        val controlPack = canonicalCountryPack(controlScope)
        val grant = UUID.randomUUID()
        val party = UUID.randomUUID()
        val operation = UUID.randomUUID()
        dataSource.connection.use { db ->
            db.execute(
                """
                INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                    channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, approved_by, approved_at,
                    approval_reason, effective_from, effective_until)
                VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'verified-pack-proof', ?, ?,
                    CURRENT_TIMESTAMP, 'verified pack approval', CURRENT_TIMESTAMP - interval '1 minute',
                    CURRENT_TIMESTAMP + interval '1 day')
                """.trimIndent(),
                grant,
                controlScope.bank,
                controlScope.establishment,
                controlOffering,
                controlPack.digest,
                staff(MAKER),
                staff(CHECKER),
            )
            insertApprovedCountryPack(db, UUID.randomUUID(), controlPack, staff(MAKER), checker = staff(CHECKER))
            val withoutCapability = db.prepareStatement(
                "SELECT set_config('openbank.catalog.verified_country_pack', '', false)",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    check(result.next())
                    insertPermit(db, grant, operation, party)
                }
            }
            assertEquals(0, withoutCapability, "V30 must refuse a permit INSERT without the verified-pack capability")
            assertTrue(verifyStoredCountryPack(db, controlPack.digest))
            assertEquals(
                1,
                insertPermit(db, grant, UUID.randomUUID(), party),
                "a verified approved pack admits the permit",
            )
        }
    }

    @Test
    fun `nanosecond envelope timestamps still admit after timestamptz rounding`() {
        val nanosOffering = seedOffering()
        val nanosScope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = nanosOffering)
        val from = Instant.parse("2026-06-01T12:00:00.123456789Z")
        val until = Instant.parse("2026-06-02T12:00:00.123457500Z")
        val nanosPack = canonicalCountryPack(nanosScope, effectiveFrom = from, effectiveUntil = until)
        dataSource.connection.use { db ->
            insertApprovedCountryPack(db, UUID.randomUUID(), nanosPack, staff(MAKER), checker = staff(CHECKER))
            assertTrue(verifyStoredCountryPack(db, nanosPack.digest))
            assertEquals(
                Instant.parse("2026-06-01T12:00:00.123457Z"),
                (
                    db.scalar(
                        "SELECT effective_from FROM country_pack_manifests WHERE digest = ?",
                        nanosPack.digest,
                    ) as java.sql.Timestamp
                    ).toInstant(),
            )
            assertEquals(
                Instant.parse("2026-06-02T12:00:00.123458Z"),
                (
                    db.scalar(
                        "SELECT effective_until FROM country_pack_manifests WHERE digest = ?",
                        nanosPack.digest,
                    ) as java.sql.Timestamp
                    ).toInstant(),
            )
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
    @Order(10)
    fun `grant proposal REST requires an approved exact-scope pack`() {
        val grantOffering = seedOffering()
        val grantScope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = grantOffering)
        val grantPack = canonicalCountryPack(grantScope)
        dataSource.connection.use { db ->
            insertApprovedCountryPack(db, UUID.randomUUID(), grantPack, staff(MAKER), checker = staff(CHECKER))
        }
        given().contentType("application/json").body(grantBody(grantScope, "f".repeat(64)))
            .post("/api/v2/passport-grants").then().statusCode(409)
        val created = given().contentType("application/json").body(grantBody(grantScope, grantPack.digest))
            .post("/api/v2/passport-grants").then().statusCode(201).extract().jsonPath()
        proposedGrant = UUID.fromString(created.getString("grantId"))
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
    @Order(11)
    fun `grant approval REST accepts the proposed grant for the approved pack`() {
        val grant = requireNotNull(proposedGrant) { "grant proposal REST test must run first" }
        given().contentType("application/json").body(mapOf("reason" to "independent grant approval"))
            .post("/api/v2/passport-grants/$grant/approve").then().statusCode(204)
        dataSource.connection.use { db ->
            assertEquals(
                staff(CHECKER),
                db.scalar("SELECT approved_by FROM passport_grants WHERE id = ?", grant),
            )
        }
    }

    private fun insertPermit(db: Connection, grant: UUID, operation: UUID, party: UUID): Int = db.prepareStatement(
        """
        INSERT INTO passport_account_permits (id, grant_id, operation, operation_id, party_id,
            product_revision_id, binding_digest, expires_at)
        VALUES (?, ?, 'OPEN', ?, ?, ?, ?, CURRENT_TIMESTAMP + interval '1 hour')
        """.trimIndent(),
    ).use { statement ->
        listOf(UUID.randomUUID(), grant, operation, party, revision, "a".repeat(64))
            .forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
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

    private fun assertForgedPermitInsertRefused(
        db: Connection,
        grant: UUID,
        operation: UUID,
        party: UUID,
        kind: String,
    ) {
        val inserted = db.prepareStatement(
            """
            INSERT INTO passport_account_permits (id, grant_id, operation, operation_id, party_id,
                product_revision_id, binding_digest, expires_at)
            VALUES (?, ?, 'OPEN', ?, ?, ?, ?, CURRENT_TIMESTAMP + interval '1 hour')
            """.trimIndent(),
        ).use { statement ->
            listOf(UUID.randomUUID(), grant, operation, party, revision, "a".repeat(64))
                .forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
        assertEquals(0, inserted, "$kind must not pass the permit INSERT trigger")
    }

    private fun assertForgedAccountAdmissionRefused(grant: UUID, operation: UUID, party: UUID, kind: String) {
        given().contentType("application/json").body(
            mapOf(
                "grantId" to grant,
                "operation" to "OPEN",
                "operationId" to operation,
                "partyId" to party,
                "revisionId" to revision,
                "binding" to "a".repeat(64),
            ),
        ).post("/api/v2/internal/passport-account-admissions").then().statusCode(409)
        dataSource.connection.use { db ->
            assertEquals(
                0L,
                db.scalar("SELECT count(*) FROM passport_account_permits WHERE operation_id = ?", operation),
                "$kind must leave no issued or consumed permit",
            )
        }
    }

    @Test
    @Order(9)
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
        ],
    )
    fun `exact account receipt replays after pack expiry but a new operation is refused`() {
        val replayOffering = seedOffering()
        val replayScope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = replayOffering)
        val expiresAt = java.time.Instant.now().plusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        val replayPack = canonicalCountryPack(replayScope, effectiveUntil = expiresAt)
        val grant = UUID.randomUUID()
        val party = UUID.randomUUID()
        val operation = UUID.randomUUID()
        dataSource.connection.use { db ->
            db.execute(
                """
                INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                    channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, effective_from, effective_until)
                VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'replay-proof', ?,
                    CURRENT_TIMESTAMP - interval '1 minute', CURRENT_TIMESTAMP + interval '1 day')
                """.trimIndent(),
                grant,
                replayScope.bank,
                replayScope.establishment,
                replayOffering,
                replayPack.digest,
                staff(MAKER),
            )
            insertApprovedCountryPack(db, UUID.randomUUID(), replayPack, staff(MAKER), checker = staff(CHECKER))
            assertEquals(
                true,
                db.scalar("SELECT approve_passport_grant(?, ?, 'independent pack approval')", grant, staff(CHECKER)),
            )
            db.execute(
                "INSERT INTO passport_grant_subject_evidence(grant_id, party_id, evidence_ref, valid_until) " +
                    "VALUES (?, ?, 'replay-subject', CURRENT_TIMESTAMP + interval '1 hour')",
                grant,
                party,
            )
        }
        val request = mapOf(
            "grantId" to grant,
            "operation" to "OPEN",
            "operationId" to operation,
            "partyId" to party,
            "revisionId" to revision,
            "binding" to "a".repeat(64),
        )
        fun admit() = given().contentType("application/json").body(request)
            .post("/api/v2/internal/passport-account-admissions")

        admit().then().statusCode(204)
        Thread.sleep(11_000)
        assertTrue(java.time.Instant.now().isAfter(expiresAt))
        admit().then().statusCode(204)
        given().contentType("application/json").body(request + ("operationId" to UUID.randomUUID()))
            .post("/api/v2/internal/passport-account-admissions").then().statusCode(409)
        dataSource.connection.use { db ->
            assertEquals(1L, db.scalar("SELECT count(*) FROM passport_account_permits WHERE grant_id = ?", grant))
        }
    }

    private fun approve(id: UUID, digest: String) = given().contentType("application/json")
        .body(mapOf("digest" to digest)).post("/api/v2/country-pack-manifests/$id/approve")

    private fun digest(): String = dataSource.connection.use {
        it.scalar("SELECT digest FROM country_pack_manifests WHERE id = ?", manifestId) as String
    }

    private fun approved(): Boolean = dataSource.connection.use {
        it.scalar("SELECT approved_by IS NOT NULL FROM country_pack_manifests WHERE id = ?", manifestId) as Boolean
    }

    private fun seedOffering(): UUID {
        val specification = UUID.randomUUID()
        val offeringId = UUID.randomUUID()
        revision = UUID.randomUUID()
        dataSource.connection.use { db ->
            db.execute(
                """
                INSERT INTO catalog_specifications (id, code, schema_id, schema_version, created_at)
                SELECT ?, ?, schema_id, schema_version, CURRENT_TIMESTAMP FROM catalog_schemas
                    WHERE schema_id = 'org.openbank.banking.legacy-product' ORDER BY schema_version DESC LIMIT 1
                """.trimIndent(),
                specification,
                "COUNTRY_PACK_$specification",
            )
            db.execute(
                "INSERT INTO catalog_offerings(id, specification_id, code, market) VALUES (?, ?, ?, '{\"countries\":[\"SK\"]}')",
                offeringId,
                specification,
                "COUNTRY_PACK_$offeringId",
            )
            db.execute(
                """
                INSERT INTO catalog_revisions (id, offering_id, revision_no, schema_id, schema_version, state,
                    content, content_hash, effective_from, maker_id, checker_id, created_at, updated_at)
                SELECT ?, ?, 1, schema_id, schema_version, 'PUBLISHED', '{}', ?, CURRENT_TIMESTAMP - interval '1 day',
                    'country-pack-maker', 'country-pack-checker', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                    FROM catalog_specifications WHERE id = ?
                """.trimIndent(),
                revision,
                offeringId,
                "1".repeat(64),
                specification,
            )
        }
        return offeringId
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

    private companion object {
        const val MAKER = "country-pack-maker-person"
        const val CHECKER = "country-pack-checker-person"
        lateinit var scope: CountryPackFixtureScope
        lateinit var pack: CanonicalCountryPackFixture
        var offering: UUID = UUID.randomUUID()
        var revision: UUID = UUID.randomUUID()
        var manifestId: UUID = UUID.randomUUID()
        var unknownProposal: UUID = UUID.randomUUID()
        var proposedGrant: UUID? = null

        fun staff(person: String): UUID = UUID.nameUUIDFromBytes("passport-staff:$person".toByteArray(Charsets.UTF_8))
    }
}
