// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.LegalInboxDatabase
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

private const val TARGET_SUB = "verified-admin-sub"
private const val OTHER_SUB = "another-admin-sub"

/**
 * ADR-0406 slice 2: the machine read and use-admission that account-service and balance-service
 * verify an elevation through. Identity-pinned to those two clients; every refusal is checked.
 */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationVerificationHttpTest {
    @Inject
    internal lateinit var store: PostgresAdminElevationStore

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var settings: AdminElevationSettings

    @Inject
    lateinit var registry: MeterRegistry

    @TestHTTPResource("/api/v1/internal/admin-elevations")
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
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
            Claim(key = "client_id", value = "openbank-account"),
            Claim(key = "sub", value = "service-account-openbank-account"),
        ],
    )
    fun `account reads the live elevation and every use is admitted into the chain under its service name`() {
        assertEquals(404, live(TARGET_SUB).statusCode(), "no record: nothing to elevate")
        val id = grant(TARGET_SUB)

        val found = live(TARGET_SUB)
        assertEquals(200, found.statusCode(), found.body())
        assertEquals(id.toString(), json.readTree(found.body())["id"].asText())
        assertEquals(false, json.readTree(found.body()).has("reason"), "the reason never leaves legal-process")

        val before = admitted("WRITE")
        assertEquals(200, use(id, TARGET_SUB).statusCode())
        assertEquals(1L, uses(id, "account-service:%"), "the use is chained with the calling service")
        assertEquals(before + 1, admitted("WRITE"), "a remote use feeds the in-use alert")

        assertEquals(409, use(id, OTHER_SUB).statusCode(), "a spoofed id of another admin is refused")
        assertEquals(409, use(UUID.randomUUID(), TARGET_SUB).statusCode(), "an unknown id is refused")
        assertEquals(1L, uses(id, "%"), "refused uses do not chain")
        assertEquals(before + 1, admitted("WRITE"), "refused uses are not counted")

        store.end(TARGET_SUB)
        assertEquals(404, live(TARGET_SUB).statusCode(), "ended: nothing to elevate")
        assertEquals(409, use(id, TARGET_SUB).statusCode(), "ended: no further admission")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-balance", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-balance"),
            Claim(key = "preferred_username", value = "service-account-openbank-balance"),
            Claim(key = "client_id", value = "openbank-balance"),
            Claim(key = "sub", value = "service-account-openbank-balance"),
        ],
    )
    fun `balance is admitted too, and an expired elevation is refused and closed`() {
        val id = grant(TARGET_SUB)
        assertEquals(200, use(id, TARGET_SUB).statusCode())
        assertEquals(1L, uses(id, "balance-service:%"))

        store.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(61))
        assertEquals(404, live(TARGET_SUB).statusCode(), "expired: not live")
        assertEquals(409, use(id, TARGET_SUB).statusCode(), "expired: refused")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-balance", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-balance"),
            Claim(key = "preferred_username", value = "service-account-openbank-balance"),
            Claim(key = "client_id", value = "openbank-balance"),
            Claim(key = "sub", value = "service-account-openbank-balance"),
        ],
    )
    fun `malformed subject, method or path is a 400`() {
        val id = grant(TARGET_SUB)
        assertEquals(400, live("").statusCode())
        assertEquals(400, post(id, """{"subject":"$TARGET_SUB","method":"TRACE","path":"/x"}""").statusCode())
        assertEquals(400, post(id, """{"subject":"$TARGET_SUB","method":"GET"}""").statusCode())
        assertEquals(400, post(id, """{"method":"GET","path":"/x"}""").statusCode())
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_API", ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "client_id", value = "openbank-services"),
            Claim(key = "sub", value = "service-account-openbank-services"),
        ],
    )
    fun `any other machine is refused, whatever roles it carries`() {
        val id = grant(TARGET_SUB)
        assertEquals(403, live(TARGET_SUB).statusCode())
        assertEquals(403, use(id, TARGET_SUB).statusCode())
        assertEquals(0L, uses(id, "%"))
    }

    @Test
    @TestSecurity(user = "elevation-admin", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = TARGET_SUB),
            Claim(key = "preferred_username", value = "elevation-admin"),
        ],
    )
    fun `a human, even the elevated admin, cannot call the machine routes`() {
        val id = grant(TARGET_SUB)
        assertEquals(403, live(TARGET_SUB).statusCode())
        assertEquals(403, use(id, TARGET_SUB).statusCode())
    }

    @Test
    @TestSecurity(user = "service-account-openbank-balance", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-balance"),
            Claim(key = "preferred_username", value = "service-account-openbank-balance"),
            Claim(key = "client_id", value = "openbank-balance"),
            Claim(key = "sub", value = "service-account-openbank-balance"),
        ],
    )
    fun `a failed append rolls back whole - the caller gets an error, and the next use chains cleanly`() {
        val id = grant(TARGET_SUB)
        assertEquals(200, use(id, TARGET_SUB).statusCode())
        val before = headSeq()
        execute(
            """
            CREATE OR REPLACE FUNCTION test_refuse_remote_use() RETURNS trigger AS $$
            BEGIN
              IF NEW.event = 'REQUEST' THEN RAISE EXCEPTION 'audit store unavailable (test)'; END IF;
              RETURN NEW;
            END $$ LANGUAGE plpgsql
            """.trimIndent(),
        )
        // AFTER, so the row and its number exist when the failure rolls them back.
        execute(
            "CREATE TRIGGER test_refuse_remote_use AFTER INSERT ON legal_admin_elevation_log " +
                "FOR EACH ROW EXECUTE FUNCTION test_refuse_remote_use()",
        )
        try {
            assertTrue(use(id, TARGET_SUB).statusCode() >= 500, "never 200 (admitted) nor 409 (a decision)")
        } finally {
            execute("ALTER TABLE legal_admin_elevation_log DISABLE TRIGGER test_refuse_remote_use")
        }
        assertEquals(1L, uses(id, "%"), "the failed use left no row")
        assertHeadMatchesLog()
        assertEquals(200, live(TARGET_SUB).statusCode(), "the elevation itself is untouched")

        assertEquals(200, use(id, TARGET_SUB).statusCode())
        assertEquals(2L, uses(id, "%"))
        assertEquals(before + 1, headSeq(), "the failed append burned no number; audit-service rejects a gap")
        assertHeadMatchesLog()
    }

    @Test
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
            Claim(key = "client_id", value = "openbank-account"),
            Claim(key = "sub", value = "service-account-openbank-account"),
        ],
    )
    fun `case scoped elevations cannot be used remotely even after approval`() {
        val before = restrictedUses()
        val ordinary = grant(TARGET_SUB)
        assertEquals(200, live(TARGET_SUB).statusCode(), "ordinary elevation is still available")
        assertEquals(200, use(ordinary, TARGET_SUB).statusCode())
        assertEquals(before, restrictedUses(), "an ordinary use does not page")
        store.end(TARGET_SUB)

        val request = ElevationRequest.validate(
            "Repair a protected account for issue triage",
            "#18908",
            listOf("ROLE_LEGAL_APPROVER"),
            "WRITE",
            restricted = true,
            caseId = UUID.fromString("11111111-2222-4333-8444-555555555555"),
        )
        val id = store.request(TARGET_SUB, request, requireApproval = true, ttl = Duration.ofMinutes(30)).id
        assertEquals(409, use(id, TARGET_SUB).statusCode(), "pending: no use")
        store.approve(id, OTHER_SUB, settings, acknowledgedRestricted = true, acknowledgedCaseId = request.caseId)
        assertEquals(404, live(TARGET_SUB).statusCode(), "no case scope may be exported")
        assertEquals(409, use(id, TARGET_SUB).statusCode(), "a direct use cannot bypass the lookup")
        assertEquals(0L, uses(id, "%"), "a refused use is not chained")
        assertEquals(before, restrictedUses(), "a refused use does not count as admitted")
    }

    private fun restrictedUses(): Double =
        registry.get("openbank.legal.admin.elevation.restricted.requests").counter().count()

    private fun admitted(access: String): Double =
        registry.get("openbank.legal.admin.elevation.requests").tag("access", access).counter().count()

    private fun headSeq(): Long = dataSource.connection.use { db ->
        db.createStatement().use { st ->
            st.executeQuery("SELECT last_seq FROM legal_admin_elevation_chain_head").use {
                it.next()
                it.getLong(1)
            }
        }
    }

    private fun assertHeadMatchesLog() = dataSource.connection.use { db ->
        db.createStatement().use { st ->
            st.executeQuery(
                "SELECT h.last_seq = l.seq AND h.last_hash = l.record_hash FROM legal_admin_elevation_chain_head h, " +
                    "(SELECT seq, record_hash FROM legal_admin_elevation_log ORDER BY seq DESC LIMIT 1) l",
            ).use {
                it.next()
                assertTrue(it.getBoolean(1), "the chain head points at the newest committed row")
            }
        }
    }

    private fun execute(sql: String) = dataSource.connection.use { db ->
        db.createStatement().use { it.execute(sql) }
    }

    private fun grant(subject: String): UUID = store.request(
        subject,
        ElevationRequest.validate(
            "Repair a protected account for issue triage",
            "#18908",
            listOf("ROLE_LEGAL_APPROVER"),
            "WRITE",
        ),
        requireApproval = false,
        ttl = Duration.ofMinutes(60),
    ).id

    private fun uses(id: UUID, pathPattern: String): Long = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = ? AND event = 'REQUEST' AND path LIKE ?",
        ).use {
            it.setObject(1, id)
            it.setString(2, pathPattern)
            it.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

    private fun live(subject: String) = client.send(
        HttpRequest.newBuilder(URI.create("$api/live?subject=$subject")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun use(id: UUID, subject: String) =
        post(id, """{"subject":"$subject","method":"POST","path":"/api/v1/protected-account-requests/x/approve"}""")

    private fun post(id: UUID, body: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$api/$id/uses"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
