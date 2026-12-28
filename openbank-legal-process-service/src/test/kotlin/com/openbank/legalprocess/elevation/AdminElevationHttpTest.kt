// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/** Flag ON, no second-person approval (the sandbox shape). */
class ElevationEnabledProfile : QuarkusTestProfile {
    override fun getEnabledAlternatives(): Set<Class<*>> = setOf(LegalElevationTestPdp::class.java)
    override fun getConfigOverrides() = mapOf(
        "openbank.authz.admin-elevation.enabled" to "true",
        "authz.enforce" to "true",
        "openbank.authz.admin-elevation.require-approval" to "false",
        "openbank.deployment-environment" to "sandbox",
    )
}

private const val ADMIN = "elevation-admin"
internal const val PLANTED_SUBJECT = "off-sub"

/** Writes a live officer elevation for [PLANTED_SUBJECT] directly, bypassing the service. */
internal fun plantLiveElevation(dataSource: DataSource) {
    dataSource.connection.use { db ->
        db.prepareStatement(
            """
            INSERT INTO legal_admin_elevation
              (elevation_id, subject, roles, access, reason, ticket_ref, status, granted_at, expires_at)
            VALUES (?, ?, ARRAY['ROLE_LEGAL_OFFICER'], 'WRITE', 'Repair a stuck legal case for issue triage', '#1',
                    'ACTIVE', now(), now() + interval '1 hour')
            """.trimIndent(),
        ).use {
            it.setObject(1, UUID.randomUUID())
            it.setString(2, PLANTED_SUBJECT)
            it.executeUpdate()
        }
    }
}
private const val VALID_BODY =
    """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#18800","roles":["ROLE_LEGAL_OFFICER"],"access":"WRITE"}"""

@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationHttpTest {
    @Inject
    internal lateinit var store: PostgresAdminElevationStore

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var settings: AdminElevationSettings

    @Inject
    lateinit var registry: MeterRegistry

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

    @AfterEach
    fun reset() {
        store.clock = Clock.systemUTC()
        dataSource.connection.use { db ->
            db.createStatement().use {
                it.execute(
                    "UPDATE legal_admin_elevation SET status = 'ENDED', ended_at = now() WHERE status <> 'ENDED'",
                )
            }
        }
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "sub", value = "admin-sub"), Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `admin is denied legal data until elevated, then reaches it, and every request is chained in the log`() {
        assertEquals(403, get("/legal-cases").statusCode(), "plain ADMIN must stay denied (ADR-0397 D5)")
        assertEquals(204, get("/admin-elevations/current").statusCode())

        val created = post("/admin-elevations", VALID_BODY)
        assertEquals(201, created.statusCode(), created.body())
        val record = json.readTree(created.body())
        val elevationId = UUID.fromString(record["id"].asText())
        assertEquals("ACTIVE", record["status"].asText())
        assertEquals(listOf("ROLE_LEGAL_OFFICER"), record["roles"].map { it.asText() })
        val ttl = Duration.between(
            java.time.Instant.parse(record["grantedAt"].asText()),
            java.time.Instant.parse(record["expiresAt"].asText()),
        )
        assertEquals(Duration.ofMinutes(60), ttl)

        assertEquals(200, get("/legal-cases").statusCode(), "a live elevation grants the legal role")
        assertEquals(409, post("/admin-elevations", VALID_BODY).statusCode(), "one open elevation per admin")

        val uses = auditCount(elevationId, "REQUEST", pathPattern = "%legal-cases%")
        assertEquals(1L, uses, "the elevated legal read is audited")
        assertNull(verifyChainAgainstCommittedOutbox(), "hash chain intact")

        assertEquals(200, post("/admin-elevations/current/end", "").statusCode())
        assertEquals(403, get("/legal-cases").statusCode(), "ended elevation grants nothing")
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "sub", value = "admin-sub"), Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `an expired elevation is a deny`() {
        assertEquals(201, post("/admin-elevations", VALID_BODY).statusCode())
        store.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(61))
        assertEquals(403, get("/legal-cases").statusCode())
        assertEquals(204, get("/admin-elevations/current").statusCode(), "reading current closes the expired record")
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `expiry between identity augmentation and final admission refuses the handler but keeps the audit`() {
        assertEquals(201, post("/admin-elevations", VALID_BODY).statusCode())
        val elevation = requireNotNull(store.live("admin-sub"))
        val expiresAt = requireNotNull(elevation.expiresAt)
        store.clock = SteppingClock(expiresAt.minusMillis(2), Duration.ofMillis(1))

        assertEquals(403, get("/legal-cases").statusCode(), "the legal resource handler must not run")
        assertEquals(
            1L,
            auditCount(elevation.id, "REQUEST", pathPattern = "%legal-cases%"),
            "the final denied expiry attempt is still recorded",
        )
        assertEquals(
            1L,
            auditCount(elevation.id, "ENDED", actorSubject = "system:expiry"),
        )
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `an audit write failure refuses the elevated request with 503 and serves nothing unaudited`() {
        val created = post("/admin-elevations", VALID_BODY)
        assertEquals(201, created.statusCode(), created.body())
        val elevationId = UUID.fromString(json.readTree(created.body())["id"].asText())
        execute(
            """
            CREATE OR REPLACE FUNCTION test_refuse_elevation_request_audit() RETURNS trigger AS $$
            BEGIN
              IF NEW.event = 'REQUEST' THEN RAISE EXCEPTION 'audit store unavailable (test)'; END IF;
              RETURN NEW;
            END $$ LANGUAGE plpgsql
            """.trimIndent(),
        )
        execute(
            "CREATE TRIGGER test_refuse_elevation_request_audit BEFORE INSERT ON legal_admin_elevation_log " +
                "FOR EACH ROW EXECUTE FUNCTION test_refuse_elevation_request_audit()",
        )
        try {
            assertEquals(503, get("/legal-cases").statusCode(), "an unauditable elevated request must not be served")
        } finally {
            execute("DROP TRIGGER IF EXISTS test_refuse_elevation_request_audit ON legal_admin_elevation_log")
            execute("DROP FUNCTION IF EXISTS test_refuse_elevation_request_audit()")
        }
        assertEquals(0L, auditCount(elevationId, "REQUEST", pathPattern = "%legal-cases%"), "nothing was recorded")
        assertEquals(200, get("/legal-cases").statusCode(), "the same elevation is served once auditing works again")
        assertNull(verifyChainAgainstCommittedOutbox(), "the failed append left the chain intact")
        assertEquals(
            0L,
            scalar("SELECT max(seq) - count(*) FROM legal_admin_elevation_anchor_outbox"),
            "the rolled-back append left no gap; audit-service accepts only head + 1",
        )
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `an elevated request refused by RolesAllowed before any filter is audited too`() {
        val created = post("/admin-elevations", VALID_BODY)
        assertEquals(201, created.statusCode(), created.body())
        val elevationId = UUID.fromString(json.readTree(created.body())["id"].asText())
        // Triage needs intake or counsel; this elevation holds officer only.
        assertEquals(403, post("/legal-inbox/${UUID.randomUUID()}/classification", "{}").statusCode())

        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        fun recorded() = auditCount(elevationId, "REQUEST", pathPattern = "%/classification")
        while (recorded() == 0L && System.nanoTime() < deadline) Thread.sleep(50)
        assertEquals(1L, recorded(), "the refused attempt is recorded once")
    }

    /** The positive control for AdminElevationDisabledHttpTest: the same record, with the flag on. */
    @Test
    @TestSecurity(user = "off-admin", roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = PLANTED_SUBJECT),
            Claim(key = "preferred_username", value = "off-admin"),
        ],
    )
    fun `flag on - a live record planted in the database elevates its subject`() {
        assertEquals(403, get("/legal-cases").statusCode())
        plantLiveElevation(dataSource)
        assertEquals(200, get("/legal-cases").statusCode())
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "sub", value = "admin-sub"), Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `missing reason, short reason, bad ticket, unknown or restricted role and bad access are 400`() {
        listOf(
            """{"ticketRef":"#1","roles":["ROLE_LEGAL_OFFICER"],"access":"READ"}""",
            """{"reason":"too short","ticketRef":"#1","roles":["ROLE_LEGAL_OFFICER"],"access":"READ"}""",
            """{"reason":"Repair a stuck legal case for issue triage","roles":["ROLE_LEGAL_OFFICER"],"access":"READ"}""",
            """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"see slack","roles":["ROLE_LEGAL_OFFICER"],"access":"READ"}""",
            """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#1","roles":[],"access":"READ"}""",
            """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#1","roles":["legal:restricted"],"access":"READ"}""",
            """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#1","roles":["ROLE_ADMIN"],"access":"READ"}""",
            """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#1","roles":["ROLE_LEGAL_OFFICER"],"access":"ALL"}""",
            VALID_BODY.replace("}", ""","restricted":true}"""),
            VALID_BODY.replace("}", ""","restricted":true,"caseId":null}"""),
            VALID_BODY.replace("}", ""","restricted":true,"caseId":"invalid-case"}"""),
            VALID_BODY.replace("}", ""","restricted":false,"caseId":"${UUID.randomUUID()}"}"""),
            VALID_BODY.replace("}", ""","caseId":"${UUID.randomUUID()}"}"""),
            "",
        ).forEach { body -> assertEquals(400, post("/admin-elevations", body).statusCode(), body) }
        assertEquals(0L, scalar("SELECT count(*) FROM legal_admin_elevation WHERE status <> 'ENDED'"))
    }

    @Test
    @TestSecurity(
        user = "service-account-openbank-services",
        roles = [ROLE_ADMIN],
        augmentors = [AdminElevationAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"), Claim(key = "sub", value = "m2m-sub"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
        ],
    )
    fun `a machine principal can never elevate, even holding ROLE_ADMIN`() {
        assertEquals(403, post("/admin-elevations", VALID_BODY).statusCode())
        assertEquals(
            0L,
            scalar("SELECT count(*) FROM legal_admin_elevation WHERE subject = 'm2m-sub'"),
        )
    }

    @Test
    @TestSecurity(user = "legal-officer", roles = ["ROLE_LEGAL_OFFICER"], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "sub", value = "o-sub"), Claim(key = "preferred_username", value = "legal-officer"),
        ],
    )
    fun `a non-admin cannot request an elevation`() {
        assertEquals(403, post("/admin-elevations", VALID_BODY).statusCode())
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "a-different-person"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `an elevation binds to sub, so a different person given the same username does not inherit it`() {
        val original = ElevationRequest.validate(
            "Repair a stuck legal case for issue triage",
            "#18800",
            listOf("ROLE_LEGAL_OFFICER"),
            "WRITE",
        )
        store.request("admin-sub", original, requireApproval = false, ttl = Duration.ofMinutes(60))
        assertEquals(403, get("/legal-cases").statusCode(), "same username, different sub: no elevation")
        assertEquals(204, get("/admin-elevations/current").statusCode())
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `restricted scope needs a second admin even in the sandbox shape, and lasts 30 minutes`() {
        val config = json.readTree(get("/admin-elevations/config").body())
        assertEquals(30, config["restrictedTtlMinutes"].asInt())
        assertEquals(true, config["restrictedRequiresApproval"].asBoolean())

        val caseId = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val created = post("/admin-elevations", VALID_BODY.replace("}", ""","restricted":true,"caseId":"$caseId"}"""))
        assertEquals(201, created.statusCode(), created.body())
        val record = json.readTree(created.body())
        assertEquals(
            "PENDING_APPROVAL",
            record["status"].asText(),
            "require-approval=false does not apply to restricted",
        )
        assertEquals(true, record["restricted"].asBoolean())
        assertEquals(caseId.toString(), record["caseId"].asText())
        val id = UUID.fromString(record["id"].asText())
        assertEquals(403, get("/legal-cases").statusCode(), "pending restricted grants nothing")
        val own = post("/admin-elevations/$id/approve", """{"restricted":true,"caseId":"$caseId"}""")
        assertEquals(409, own.statusCode(), "maker is never checker")
        assertEquals(403, get("/legal-cases").statusCode(), "still pending")

        val active = store.approve(id, "second-admin-sub", settings, true, caseId)
        assertEquals(Duration.ofMinutes(30), Duration.between(active.grantedAt, active.expiresAt))
        assertEquals(200, get("/legal-cases").statusCode())
        assertNull(verifyChainAgainstCommittedOutbox())

        store.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(31))
        assertEquals(403, get("/legal-cases").statusCode(), "denied after 30 minutes")
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `a restricted read is audited with the case id`() {
        val caseId = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val id = grantRestricted()
        get("/legal-cases/$caseId")
        assertEquals(
            1L,
            scalar("SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = '$id' AND case_id = '$caseId'"),
        )
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `a restricted request refused by RolesAllowed is audited with the case id`() {
        val caseId = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val id = grantRestricted()
        // Confirmation needs approver or supervisor; this elevation holds officer only.
        val path = "/legal-cases/$caseId/restrictions/${UUID.randomUUID()}/confirmation"
        assertEquals(403, post(path, "{}").statusCode())

        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (auditCount(id, "REQUEST", "%/confirmation") == 0L && System.nanoTime() < deadline) Thread.sleep(50)
        assertEquals(1L, auditCount(id, "REQUEST", "%/confirmation"), "control: the refusal is recorded once")
        assertEquals(
            1L,
            scalar("SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = '$id' AND case_id = '$caseId'"),
        )
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `only a restricted use increments the counter behind the critical alert`() {
        assertEquals(201, post("/admin-elevations", VALID_BODY).statusCode())
        val before = restrictedUses()
        assertEquals(200, get("/legal-cases").statusCode())
        assertEquals(before, restrictedUses(), "an ordinary use does not page")
        reset()
        grantRestricted()
        assertEquals(200, get("/legal-cases").statusCode())
        assertEquals(before + 1, restrictedUses())
    }

    private fun restrictedUses(): Double =
        registry.get("openbank.legal.admin.elevation.restricted.requests").counter().count()

    private fun grantRestricted(): UUID {
        val request = ElevationRequest.validate(
            "Repair a stuck legal case for issue triage",
            "#18800",
            listOf("ROLE_LEGAL_OFFICER"),
            "READ",
            restricted = true,
            caseId = UUID.fromString("11111111-2222-4333-8444-555555555555"),
        )
        val pending = store.request("admin-sub", request, requireApproval = true, ttl = Duration.ofMinutes(30))
        return store.approve(pending.id, "second-admin-sub", settings, true, request.caseId).id
    }

    @Test
    @TestSecurity(user = ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "admin-sub"),
            Claim(key = "preferred_username", value = ADMIN),
        ],
    )
    fun `an ordinary sandbox elevation never records a case id`() {
        val created = json.readTree(post("/admin-elevations", VALID_BODY).body())
        assertEquals(false, created["restricted"].asBoolean())
        get("/legal-cases/${UUID.randomUUID()}")
        assertEquals(
            0L,
            scalar(
                "SELECT count(*) FROM legal_admin_elevation_log " +
                    "WHERE elevation_id = '${created["id"].asText()}' AND case_id IS NOT NULL",
            ),
        )
    }

    @Suppress("NestedBlockDepth")
    private fun verifyChainAgainstCommittedOutbox(): Long? = PostgresAdminElevationStore(dataSource) {
        dataSource.connection.use { db ->
            db.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT seq, hash FROM legal_admin_elevation_anchor_outbox ORDER BY seq DESC LIMIT 1",
                ).use { result ->
                    if (result.next()) AdminElevationAnchor(result.getLong(1), result.getString(2)) else null
                }
            }
        }
    }.verifyChain()

    private fun scalar(sql: String): Long = dataSource.connection.use { db ->
        db.createStatement().use { st ->
            st.executeQuery(sql).use {
                it.next()
                it.getLong(1)
            }
        }
    }

    private fun execute(sql: String) = dataSource.connection.use { db ->
        db.createStatement().use { it.execute(sql) }
    }

    private fun auditCount(
        elevationId: UUID,
        event: String,
        pathPattern: String? = null,
        actorSubject: String? = null,
    ): Long = dataSource.connection.use { db ->
        db.prepareStatement(
            """
            SELECT count(*) FROM legal_admin_elevation_log
            WHERE elevation_id = ? AND event = ?
              AND (?::text IS NULL OR path LIKE ?)
              AND (?::text IS NULL OR actor_subject = ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, elevationId)
            statement.setString(2, event)
            statement.setString(3, pathPattern)
            statement.setString(4, pathPattern)
            statement.setString(5, actorSubject)
            statement.setString(6, actorSubject)
            statement.executeQuery().use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }

    private fun get(path: String) =
        client.send(HttpRequest.newBuilder(URI.create("$api$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun post(path: String, body: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$api$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private class SteppingClock(private val start: Instant, private val step: Duration) : Clock() {
        private val reads = AtomicLong()

        override fun instant(): Instant = start.plus(step.multipliedBy(reads.getAndIncrement()))

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }
}

@Alternative
@ApplicationScoped
class LegalElevationTestPdp : PolicyDecisionPoint {
    override suspend fun allow(query: AuthzQuery): AuthzDecision =
        AuthzDecision(allow = query.action.startsWith("legal."), reason = "elevation-test")
}
