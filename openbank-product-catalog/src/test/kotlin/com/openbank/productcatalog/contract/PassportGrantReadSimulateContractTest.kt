// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.contract

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.CanonicalCountryPackFixture
import com.openbank.productcatalog.CountryPackFixtureScope
import com.openbank.productcatalog.CountryPackSigningTestResource
import com.openbank.productcatalog.canonicalCountryPack
import com.openbank.productcatalog.insertApprovedCountryPack
import com.openbank.productcatalog.verifyStoredCountryPack
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/**
 * Admin-UI slice U2: read-only passport grants and the admission dry run.
 *
 * The decisive claim is parity: for every fixture, the authoritative plpgsql admission
 * (`admit_passport_account` / `admit_passport_commitment`, run in a rolled-back transaction) and
 * `POST /api/v2/passport-grants/simulate` agree on admit vs refuse. The second claim is that the
 * simulation writes nothing.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@QuarkusTestResource(CountryPackSigningTestResource::class)
class PassportGrantReadSimulateContractTest {
    @Inject
    lateinit var dataSource: DataSource

    // ---------------------------------------------------------------- parity

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `simulation and real admission agree on every fixture`() {
        val fixtures = listOf(
            "admits" to Fixture(),
            "admits without evidence row" to Fixture(evidenceHours = null),
            "unapproved" to Fixture(approved = false),
            "revoked" to Fixture(revoked = true),
            "not yet effective" to Fixture(grantFromHours = 2, grantUntilHours = 48),
            "expired" to Fixture(grantFromHours = -48, grantUntilHours = -1),
            "market lacks host" to Fixture(marketCountry = "AT"),
            "revision draft" to Fixture(revisionState = "DRAFT"),
            "revision not yet effective" to Fixture(revisionFromHours = 2),
            "revision ended" to Fixture(revisionFromHours = -48, revisionToHours = -1),
            "branch account" to Fixture(mode = "BRANCH"),
            "country pack missing" to Fixture(countryPack = "MISSING"),
            "country pack pending" to Fixture(countryPack = "PENDING"),
            "country pack tampered" to Fixture(countryPack = "TAMPERED"),
            "approved malformed snapshot with self-consistent hash" to Fixture(countryPack = "MALFORMED"),
            "approved canonical snapshot under a foreign digest" to Fixture(countryPack = "DIGEST_SWAP"),
            "approved snapshot with a formatted invalid signature" to Fixture(countryPack = "BAD_SIGNATURE"),
        )
        val loanFixtures = listOf(
            "fos loan" to Fixture(operation = "SIGN"),
            "branch loan" to Fixture(operation = "DISBURSE", mode = "BRANCH"),
            "loan revoked" to Fixture(operation = "SIGN", revoked = true),
            "loan wrong country" to Fixture(operation = "SIGN", askCountry = "AT"),
            "loan wrong channel" to Fixture(operation = "SIGN", askChannel = "BRANCH_DESK"),
        )
        val outcomes = (fixtures + loanFixtures).map { (name, fixture) ->
            val seeded = seed(fixture)
            // The dry run never reads subject evidence, so it predicts admission FOR a party holding live
            // evidence. Give the real path exactly that party; the fixture's own evidence row is irrelevant.
            val real = realAdmission(seeded.withLiveEvidence())
            val simulated = simulate(seeded.simulationBody()).then().statusCode(200).extract().jsonPath()
            assertEquals(real, simulated.getBoolean("wouldAdmit"), "parity broken for fixture '$name'")
            name to real
        }
        // Guard against a vacuous parity run: both outcomes must occur.
        assertEquals(setOf(true, false), outcomes.map { it.second }.toSet())
    }

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `self consistent forged evidence refuses grant approval admission simulation and every write`() {
        listOf("MALFORMED", "DIGEST_SWAP", "BAD_SIGNATURE").forEach { kind ->
            val proposed = seed(Fixture(approved = false, countryPack = kind))
            dataSource.connection.use { db ->
                assertEquals(
                    false,
                    db.scalar("SELECT approve_passport_grant(?, ?, 'forged pack')", proposed.grant, UUID.randomUUID()),
                    "$kind must not pass grant approval",
                )
            }
            val approved = seed(Fixture(countryPack = kind)).withLiveEvidence()
            val before = counts()
            assertEquals(false, realAdmission(approved), "$kind must not issue or consume a permit")
            val simulated = simulate(approved.simulationBody()).then().statusCode(200).extract().jsonPath()
            assertEquals(false, simulated.getBoolean("wouldAdmit"), "$kind must not pass the simulator")
            assertEquals("COUNTRY_PACK_NOT_APPROVED", simulated.getString("reasonCode"))
            assertEquals(before, counts(), "$kind must not write permits, refusals, outbox rows or grant changes")
        }
    }

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `refusals carry the stable reason code of the first failed check`() {
        val expectations = mapOf(
            Fixture(approved = false) to "GRANT_NOT_APPROVED",
            Fixture(revoked = true) to "GRANT_REVOKED",
            Fixture(grantFromHours = -48, grantUntilHours = -1) to "GRANT_EXPIRED",
            Fixture(marketCountry = "AT") to "HOST_COUNTRY_NOT_IN_OFFERING_MARKET",
            Fixture(revisionState = "DRAFT") to "REVISION_NOT_PUBLISHED",
            Fixture(askCountry = "AT") to "NO_MATCHING_GRANT",
            Fixture(countryPack = "MISSING") to "COUNTRY_PACK_NOT_APPROVED",
            Fixture(countryPack = "PENDING") to "COUNTRY_PACK_NOT_APPROVED",
            Fixture(countryPack = "TAMPERED") to "COUNTRY_PACK_NOT_APPROVED",
            Fixture(countryPack = "MALFORMED") to "COUNTRY_PACK_NOT_APPROVED",
            Fixture(countryPack = "DIGEST_SWAP") to "COUNTRY_PACK_NOT_APPROVED",
            Fixture(countryPack = "BAD_SIGNATURE") to "COUNTRY_PACK_NOT_APPROVED",
        )
        expectations.forEach { (fixture, code) ->
            val json = simulate(seed(fixture).simulationBody()).then().statusCode(200).extract().jsonPath()
            assertEquals("REFUSE", json.getString("decision"))
            assertEquals(code, json.getString("reasonCode"))
        }
        val unknownRevision = seed(Fixture()).simulationBody() + ("revisionId" to UUID.randomUUID().toString())
        assertEquals("REVISION_NOT_FOUND", simulate(unknownRevision).jsonPath().getString("reasonCode"))
    }

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `the dry run is not a subject-evidence oracle`() {
        val seeded = seed(Fixture(evidenceHours = 1))
        val body = seeded.simulationBody() + ("evaluationTime" to OffsetDateTime.now().plusMinutes(5).toString())
        val withEvidence = simulate(body).then().statusCode(200).extract().asString()
        // A real admission for that party, with its evidence, would admit; without it, would refuse.
        assertEquals(true, realAdmission(seeded))
        dataSource.connection.use { db ->
            db.prepareStatement("DELETE FROM passport_grant_subject_evidence WHERE grant_id = ?").use {
                it.setObject(1, seeded.grant)
                assertEquals(1, it.executeUpdate())
            }
        }
        assertEquals(false, realAdmission(seeded))
        val withoutEvidence = simulate(body).then().statusCode(200).extract().asString()
        assertEquals(withEvidence, withoutEvidence, "the dry run must not reveal whether evidence exists")
        val json = JsonPath(withoutEvidence)
        assertEquals("ADMIT_IF_SUBJECT_EVIDENCE", json.getString("decision"))
        assertEquals(
            "NOT_EVALUATED",
            json.getString("candidates[0].checks.find { it.check == 'SUBJECT_EVIDENCE_VALID' }.outcome"),
        )
    }

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `simulation writes no permit, refusal, outbox or grant row`() {
        val seeded = (1..3).map { seed(Fixture(operation = if (it == 1) "OPEN" else "SIGN", evidenceHours = 1)) }
        val before = counts()
        seeded.forEach { simulate(it.simulationBody()).then().statusCode(200) }
        seeded.forEach { simulate(it.simulationBody() + ("operation" to "DISBURSE")).then().statusCode(200) }
        assertEquals(before, counts())
    }

    // ---------------------------------------------------------------- reads

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `a grant reads back with derived state and decision fields`() {
        val approved = seed(Fixture())
        val revoked = seed(Fixture(revoked = true))
        val proposed = seed(Fixture(approved = false))
        val expired = seed(Fixture(grantFromHours = -48, grantUntilHours = -1))
        mapOf(approved to "APPROVED", revoked to "REVOKED", proposed to "PROPOSED", expired to "EXPIRED")
            .forEach { (seeded, state) ->
                val json = given().get("/api/v2/passport-grants/${seeded.grant}").then().statusCode(200)
                    .extract().jsonPath()
                assertEquals(state, json.getString("state"))
                assertEquals(seeded.fixture.packSetDigest, json.getString("packSetDigest"))
            }
        assertRedacted(revoked.grant)
    }

    @Test
    @TestSecurity(user = "synthetic-reader", roles = ["CATALOG_SCOPE_READ"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "scope", value = "catalog:read"),
        ],
    )
    fun `a catalogue reader receives no decision evidence`() = assertRedacted(seed(Fixture(revoked = true)).grant)

    @Test
    @TestSecurity(user = "synthetic-publisher", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "synthetic-publisher"),
            Claim(key = "person_id", value = "synthetic-person-1"),
            Claim(key = "scope", value = "catalog:read catalog:publish"),
            Claim(key = "sub", value = "synthetic-publisher-subject"),
        ],
    )
    fun `a publisher without strong authentication receives no decision evidence`() =
        assertRedacted(seed(Fixture(revoked = true)).grant)

    @Test
    @TestSecurity(user = "synthetic-publisher", roles = ["CATALOG_SCOPE_PUBLISH", "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "synthetic-publisher"),
            Claim(key = "person_id", value = "synthetic-person-1"),
            Claim(key = "scope", value = "catalog:read catalog:publish"),
            Claim(key = "amr", value = "mfa"),
            Claim(key = "sub", value = "synthetic-publisher-subject"),
        ],
    )
    fun `a machine token with publish scope receives no decision evidence`() =
        assertRedacted(seed(Fixture(revoked = true)).grant)

    @Test
    @TestSecurity(user = "synthetic-publisher", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "some-other-client"),
            Claim(key = "preferred_username", value = "synthetic-publisher"),
            Claim(key = "person_id", value = "synthetic-person-1"),
            Claim(key = "scope", value = "catalog:read catalog:publish"),
            Claim(key = "amr", value = "mfa"),
            Claim(key = "sub", value = "synthetic-publisher-subject"),
        ],
    )
    fun `a publisher outside the Admin UI client receives no decision evidence`() =
        assertRedacted(seed(Fixture(revoked = true)).grant)

    @Test
    @TestSecurity(user = "synthetic-publisher", roles = ["CATALOG_SCOPE_PUBLISH"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "synthetic-publisher"),
            Claim(key = "person_id", value = "synthetic-person-1"),
            Claim(key = "scope", value = "catalog:read catalog:publish"),
            Claim(key = "amr", value = "mfa"),
            Claim(key = "sub", value = "synthetic-publisher-subject"),
        ],
    )
    fun `a strongly authenticated staff publisher receives the full decision evidence`() {
        val revoked = seed(Fixture(revoked = true))
        val detail = given().get("/api/v2/passport-grants/${revoked.grant}").then().statusCode(200)
            .extract().jsonPath()
        assertEquals(true, detail.getBoolean("decisionEvidenceIncluded"))
        assertEquals("synthetic-proof", detail.getString("evidenceRef"))
        assertEquals("synthetic approval", detail.getString("approvalReason"))
        assertEquals("synthetic revoke", detail.getString("revokeReason"))
        EVIDENCE_FIELDS.filter { it.endsWith("By") }.forEach { assertNotNull(detail.getString(it), it) }
        val listed = given().queryParam("offeringId", revoked.offering).get("/api/v2/passport-grants")
            .then().statusCode(200).extract().jsonPath()
        assertEquals(true, listed.getBoolean("items[0].decisionEvidenceIncluded"))
        assertEquals("synthetic revoke", listed.getString("items[0].revokeReason"))
    }

    /** Both the detail and the list must omit every decision-evidence member. */
    private fun assertRedacted(grant: UUID) {
        val offering = dataSource.connection.use {
            it.uuid("SELECT offering_id FROM passport_grants WHERE id = ?", grant)
        }
        val detail = given().get("/api/v2/passport-grants/$grant").then().statusCode(200).extract().jsonPath()
        val listed = given().queryParam("offeringId", offering).get("/api/v2/passport-grants")
            .then().statusCode(200).extract().jsonPath()
        assertEquals(false, detail.getBoolean("decisionEvidenceIncluded"))
        assertEquals(false, listed.getBoolean("items[0].decisionEvidenceIncluded"))
        assertEquals("REVOKED", detail.getString("state"))
        EVIDENCE_FIELDS.forEach { field ->
            assertNull(detail.getString(field), "detail leaks $field")
            assertNull(listed.getString("items[0].$field"), "list leaks $field")
        }
    }

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `list filters by derived state and offering, and pages without overlap`() {
        val offering = seed(Fixture()).offering
        (1..4).forEach { seed(Fixture(revoked = it % 2 == 0), offering = offering) }
        val revoked = given().queryParam("offeringId", offering).queryParam("state", "REVOKED")
            .get("/api/v2/passport-grants").then().statusCode(200).extract().jsonPath()
        assertEquals(2, revoked.getList<Any>("items").size)
        assertEquals(setOf("REVOKED"), revoked.getList<String>("items.state").toSet())

        val first = page(offering, null)
        val second = page(offering, first.getString("nextCursor"))
        val third = page(offering, second.getString("nextCursor"))
        val ids = listOf(first, second, third).flatMap { it.getList<String>("items.grantId") }
        assertEquals(5, ids.size)
        assertEquals(ids.sorted(), ids)
        assertEquals(5, ids.toSet().size)
        assertNull(third.getString("nextCursor"))
    }

    private fun page(offering: UUID, after: String?): JsonPath {
        val request = given().queryParam("offeringId", offering).queryParam("limit", 2)
        if (after != null) request.queryParam("after", after)
        return request.get("/api/v2/passport-grants").then().statusCode(200).extract().jsonPath()
    }

    // ---------------------------------------------------------------- negatives

    @Test
    @TestSecurity(user = "synthetic-viewer", roles = ["ROLE_VIEWER"])
    fun `malformed input is a 400 and an unknown grant a 404, never a 500`() {
        given().get("/api/v2/passport-grants/${UUID.randomUUID()}").then().statusCode(404)
        given().get("/api/v2/passport-grants/not-a-uuid").then().statusCode(400)
        listOf("limit" to "0", "limit" to "abc", "limit" to "201", "mode" to "SUBSIDIARY", "state" to "LIVE")
            .plus(listOf("hostCountry" to "sk", "offeringId" to "x", "after" to "x"))
            .forEach { (key, value) ->
                given().queryParam(key, value).get("/api/v2/passport-grants").then().statusCode(400)
            }
        val valid = seed(Fixture()).simulationBody()
        listOf(
            valid - "bankId",
            valid - "revisionId",
            valid + ("mode" to "SUBSIDIARY"),
            valid + ("operation" to "CLOSE"),
            valid + ("evaluationTime" to "yesterday"),
            valid + ("packSetDigest" to "XYZ"),
            valid + ("channel" to " "),
        ).forEach { simulate(it).then().statusCode(400) }
        given().contentType("application/json").body("{").post("/api/v2/passport-grants/simulate")
            .then().statusCode(400)
        given().contentType("application/json").post("/api/v2/passport-grants/simulate").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "synthetic-machine", roles = ["ROLE_API"])
    fun `a machine role without a catalogue read role is refused`() {
        given().get("/api/v2/passport-grants").then().statusCode(403)
        given().get("/api/v2/passport-grants/${UUID.randomUUID()}").then().statusCode(403)
        simulate(mapOf("bankId" to UUID.randomUUID().toString())).then().statusCode(403)
    }

    @Test
    fun `anonymous reads are refused`() {
        given().get("/api/v2/passport-grants").then().statusCode(401)
        simulate(mapOf("bankId" to UUID.randomUUID().toString())).then().statusCode(401)
    }

    // ---------------------------------------------------------------- fixtures

    private data class Fixture(
        val operation: String = "OPEN",
        val mode: String = "FOS",
        val approved: Boolean = true,
        val revoked: Boolean = false,
        val grantFromHours: Long = -24,
        val grantUntilHours: Long = 24,
        val evidenceHours: Long? = 1,
        val marketCountry: String = "SK",
        val revisionState: String = "PUBLISHED",
        val revisionFromHours: Long = -24,
        val revisionToHours: Long? = null,
        val askCountry: String = "SK",
        val askChannel: String = "WEB",
        val countryPack: String = "APPROVED",
        val packSetDigest: String = UUID.randomUUID().toString().replace("-", "").repeat(2),
    )

    private data class Seeded(
        val fixture: Fixture,
        val grant: UUID,
        val offering: UUID,
        val revision: UUID,
        val party: UUID,
        val bank: UUID,
        val establishment: UUID,
    ) {
        fun simulationBody(): Map<String, String> = mapOf(
            "bankId" to bank.toString(),
            "establishmentId" to establishment.toString(),
            "hostCountry" to fixture.askCountry,
            "mode" to fixture.mode,
            "revisionId" to revision.toString(),
            "channel" to fixture.askChannel,
            "customerSegment" to "RETAIL",
            "operation" to fixture.operation,
        )
    }

    private fun simulate(body: Map<String, String>) =
        given().contentType("application/json").body(body).post("/api/v2/passport-grants/simulate")

    private fun seed(fixture: Fixture, offering: UUID? = null): Seeded = dataSource.connection.use { db ->
        val offeringId = offering ?: db.seedOffering(fixture)
        val revision = db.uuid("SELECT id FROM catalog_revisions WHERE offering_id = ? LIMIT 1", offeringId)
        val grant = UUID.randomUUID()
        val bank = UUID.randomUUID()
        val establishment = UUID.randomUUID()
        val party = UUID.randomUUID()
        val pack = canonicalCountryPack(
            CountryPackFixtureScope(bank, establishment, mode = fixture.mode, offering = offeringId),
        )
        val storedDigest = if (fixture.countryPack == "DIGEST_SWAP") {
            pack.digest.dropLast(1) + if (pack.digest.last() == '0') '1' else '0'
        } else {
            pack.digest
        }
        val scopedFixture = fixture.copy(packSetDigest = storedDigest)
        db.execute(
            """
            INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id,
                channel, customer_segment, pack_set_digest, evidence_ref, proposed_by,
                approved_by, approved_at, approval_reason, effective_from, effective_until,
                revoked_at, revoked_by, revoke_reason)
            VALUES (?, ?, ?, 'SK', ?, ?, 'WEB', 'RETAIL', ?, 'synthetic-proof', ?,
                CAST(? AS UUID), CASE WHEN ? THEN CURRENT_TIMESTAMP - interval '1 minute' END,
                CASE WHEN ? THEN 'synthetic approval' END,
                CURRENT_TIMESTAMP + make_interval(hours => ?), CURRENT_TIMESTAMP + make_interval(hours => ?),
                CASE WHEN ? THEN CURRENT_TIMESTAMP - interval '1 second' END, CAST(? AS UUID),
                CASE WHEN ? THEN 'synthetic revoke' END)
            """.trimIndent(),
            grant, bank, establishment, fixture.mode, offeringId, storedDigest, UUID.randomUUID(),
            if (fixture.approved) UUID.randomUUID() else null, fixture.approved, fixture.approved,
            fixture.grantFromHours.toInt(), fixture.grantUntilHours.toInt(),
            fixture.revoked, if (fixture.revoked) UUID.randomUUID() else null, fixture.revoked,
        )
        db.seedCountryPack(fixture, grant, pack, storedDigest)
        fixture.evidenceHours?.let { hours ->
            db.execute(
                """
                INSERT INTO passport_grant_subject_evidence (grant_id, party_id, evidence_ref, valid_until)
                VALUES (?, ?, 'synthetic-subject', CURRENT_TIMESTAMP + make_interval(hours => ?))
                """.trimIndent(),
                grant,
                party,
                hours.toInt(),
            )
        }
        Seeded(scopedFixture, grant, offeringId, revision, party, bank, establishment)
    }

    private fun Connection.seedCountryPack(
        fixture: Fixture,
        grant: UUID,
        pack: CanonicalCountryPackFixture,
        storedDigest: String,
    ) {
        if (fixture.countryPack == "MISSING") return
        insertApprovedCountryPack(
            this,
            grant,
            pack,
            UUID.randomUUID(),
            approved = fixture.countryPack != "PENDING",
            snapshot = if (fixture.countryPack in setOf("TAMPERED", "MALFORMED")) "{}" else pack.snapshot,
            digest = storedDigest,
            signatureValue = if (fixture.countryPack == "BAD_SIGNATURE") {
                "A".repeat(86) + "=="
            } else {
                pack.manifest.signature!!.value
            },
        )
    }

    private fun Connection.seedOffering(fixture: Fixture): UUID = UUID.randomUUID().also { id ->
        val db = this
        val loan = fixture.operation in setOf("SIGN", "DISBURSE")
        val specification = UUID.randomUUID()
        db.execute(
            """
            INSERT INTO catalog_specifications (id, code, schema_id, schema_version, created_at)
            SELECT ?, ?, schema_id, schema_version, CURRENT_TIMESTAMP FROM catalog_schemas
                WHERE schema_id = ? ORDER BY schema_version DESC LIMIT 1
            """.trimIndent(),
            specification,
            "SPEC_$specification",
            if (loan) LOAN_SCHEMA else "org.openbank.banking.legacy-product",
        )
        db.execute(
            """
            INSERT INTO catalog_offerings (id, specification_id, code, market)
            VALUES (?, ?, ?, jsonb_build_object('countries', jsonb_build_array(CAST(? AS text))))
            """.trimIndent(),
            id,
            specification,
            "OFFER_$id",
            fixture.marketCountry,
        )
        val revision = UUID.randomUUID()
        val published = fixture.revisionState == "PUBLISHED"
        db.execute(
            """
            INSERT INTO catalog_revisions (id, offering_id, revision_no, schema_id, schema_version,
                state, content, content_hash, effective_from, effective_to, maker_id, checker_id,
                created_at, updated_at)
            SELECT ?, ?, 1, s.schema_id, s.schema_version, ?, '{}', ?,
                CURRENT_TIMESTAMP + make_interval(hours => ?),
                CURRENT_TIMESTAMP + make_interval(hours => CAST(? AS INT)),
                'synthetic_maker', CAST(? AS VARCHAR), CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                FROM catalog_specifications s WHERE s.id = ?
            """.trimIndent(),
            revision,
            id,
            fixture.revisionState,
            CONTENT_HASH,
            fixture.revisionFromHours.toInt(),
            fixture.revisionToHours?.toInt(),
            if (published) "synthetic_checker" else null,
            specification,
        )
    }

    private fun Seeded.withLiveEvidence(): Seeded = also {
        dataSource.connection.use { db ->
            db.prepareStatement(
                """
                INSERT INTO passport_grant_subject_evidence (grant_id, party_id, evidence_ref, valid_until)
                VALUES (?, ?, 'synthetic-subject', CURRENT_TIMESTAMP + interval '1 hour')
                ON CONFLICT (grant_id, party_id) DO UPDATE SET valid_until = EXCLUDED.valid_until
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, grant)
                statement.setObject(2, party)
                assertEquals(1, statement.executeUpdate())
            }
        }
    }

    /** Runs the authoritative admission and rolls it back, so the fixture stays reusable. */
    private fun realAdmission(seeded: Seeded): Boolean = dataSource.connection.use { db ->
        db.autoCommit = false
        try {
            val f = seeded.fixture
            verifyStoredCountryPack(db, f.packSetDigest)
            val receipt = if (f.operation in setOf("OPEN", "ACTIVATE")) {
                db.scalar(
                    "SELECT admit_passport_account(?, ?, ?, ?, ?, ?)",
                    seeded.grant,
                    f.operation,
                    UUID.randomUUID(),
                    seeded.party,
                    seeded.revision,
                    HASH,
                )
            } else {
                db.scalar(
                    "SELECT admit_passport_commitment(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    seeded.grant, f.operation, UUID.randomUUID(), seeded.party, seeded.revision, HASH,
                    f.askCountry, seeded.bank, seeded.establishment, f.askChannel, "RETAIL", f.packSetDigest,
                    CONTENT_HASH, LOAN_SCHEMA, f.mode,
                )
            }
            receipt != null
        } finally {
            db.rollback()
        }
    }

    private fun counts(): List<Long> = dataSource.connection.use { db ->
        listOf("passport_account_permits", "passport_commitment_refusals", "catalog_outbox", "passport_grants")
            .map { (db.scalar("SELECT count(*) FROM $it") as Number).toLong() }
    }

    private fun Connection.uuid(sql: String, vararg values: Any?): UUID = scalar(sql, *values) as UUID

    private fun Connection.scalar(sql: String, vararg values: Any?): Any? = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use { result ->
            check(result.next())
            result.getObject(1)
        }
    }

    private fun Connection.execute(sql: String, vararg values: Any?) = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        assertEquals(1, statement.executeUpdate())
    }

    private companion object {
        val EVIDENCE_FIELDS =
            listOf("evidenceRef", "proposedBy", "approvedBy", "approvalReason", "revokedBy", "revokeReason")
        val HASH = "a".repeat(64)
        val CONTENT_HASH = "1".repeat(64)
        const val LOAN_SCHEMA = "org.openbank.banking.loan"
    }
}
