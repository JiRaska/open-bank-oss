// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.LegalInboxDatabase
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** Flag ON with second-person approval (the default when the flag is on). */
class ElevationApprovalProfile : QuarkusTestProfile {
    override fun getEnabledAlternatives(): Set<Class<*>> = setOf(LegalElevationTestPdp::class.java)
    override fun getConfigOverrides() = mapOf(
        "openbank.authz.admin-elevation.enabled" to "true",
        "authz.enforce" to "true",
        "openbank.deployment-environment" to "sandbox",
    )
}

private const val APPROVER_SUB = "approver-admin-sub"
private const val REQUESTER_SUB = "requester-admin-sub"

/** ADR-0406 slice 2 approver inbox: a second admin decides; the requester never decides their own. */
@QuarkusTest
@TestProfile(ElevationApprovalProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationApprovalHttpTest {
    @Inject
    internal lateinit var store: PostgresAdminElevationStore

    @Inject
    lateinit var dataSource: DataSource

    @TestHTTPResource("/api/v1/admin-elevations")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

    @AfterEach
    fun reset() {
        dataSource.connection.use { db ->
            db.createStatement().use {
                it.execute(
                    "UPDATE legal_admin_elevation SET status = 'ENDED', ended_at = now() WHERE status <> 'ENDED'",
                )
            }
        }
    }

    @Test
    @TestSecurity(user = "approver-admin", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = APPROVER_SUB),
            Claim(key = "preferred_username", value = "approver-admin"),
        ],
    )
    fun `a second admin sees the pending request, approves one and rejects another`() {
        val first = pending(REQUESTER_SUB)
        val second = pending("third-admin-sub")
        val own = pending(APPROVER_SUB)

        val inbox = json.readTree(get("/pending").body())
        val byId = inbox.associateBy { it["id"].asText() }
        assertEquals(false, byId.getValue(first.toString())["requestedByCaller"].asBoolean())
        assertEquals(true, byId.getValue(own.toString())["requestedByCaller"].asBoolean(), "bound to sub")
        assertEquals("$REQUESTER_SUB-name", byId.getValue(first.toString())["username"].asText())
        assertNotNull(byId.getValue(first.toString())["requestedAt"].asText())

        val approved = post("/$first/approve")
        assertEquals(200, approved.statusCode(), approved.body())
        assertEquals("ACTIVE", json.readTree(approved.body())["status"].asText())
        assertEquals(APPROVER_SUB, json.readTree(approved.body())["approvedBy"].asText())

        val rejected = post("/$second/reject")
        assertEquals(200, rejected.statusCode(), rejected.body())
        assertEquals("ENDED", json.readTree(rejected.body())["status"].asText())
        assertEquals(null, store.live("third-admin-sub"), "a rejected request never goes live")
        assertEquals(1L, logged(second, "REJECTED", APPROVER_SUB), "the rejection is chained with the rejector")
        assertEquals(0L, logged(second, "ENDED", APPROVER_SUB), "and is not mistaken for a withdrawal")

        assertEquals(409, post("/$second/approve").statusCode(), "a rejected request cannot then be approved")
        assertEquals(409, post("/$first/reject").statusCode(), "an active elevation is not pending")
        assertEquals(404, post("/${UUID.randomUUID()}/reject").statusCode())
    }

    @Test
    @TestSecurity(user = "requester-admin", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = REQUESTER_SUB),
            Claim(key = "preferred_username", value = "requester-admin"),
        ],
    )
    fun `the requester can neither approve nor reject their own request`() {
        val own = pending(REQUESTER_SUB)
        assertEquals(409, post("/$own/approve").statusCode(), "self-approval is refused")
        assertEquals(409, post("/$own/reject").statusCode(), "self-rejection is refused")
        assertEquals(ElevationStatus.PENDING_APPROVAL, store.current(REQUESTER_SUB)?.status)
        assertEquals(null, store.live(REQUESTER_SUB))
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"), Claim(key = "sub", value = "m2m-sub"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
        ],
    )
    fun `a machine cannot read the inbox or decide, even holding ROLE_ADMIN`() {
        val pending = pending(REQUESTER_SUB)
        assertEquals(403, get("/pending").statusCode())
        assertEquals(403, post("/$pending/approve").statusCode())
        assertEquals(403, post("/$pending/reject").statusCode())
    }

    @Test
    @TestSecurity(user = "requester-admin", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = REQUESTER_SUB),
            Claim(key = "preferred_username", value = "requester-admin"),
        ],
    )
    fun `a request stores the requester's username from the token, beside the sub`() {
        val created = client.send(
            HttpRequest.newBuilder(api).header("Content-Type", "application/json").POST(
                HttpRequest.BodyPublishers.ofString(
                    """{"reason":"Repair a protected account for issue triage","ticketRef":"#18908",""" +
                        """"roles":["ROLE_LEGAL_OFFICER"],"access":"READ"}""",
                ),
            ).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(201, created.statusCode(), created.body())
        val row = json.readTree(get("/pending").body()).single()
        assertEquals("requester-admin", row["username"].asText())
        assertEquals(REQUESTER_SUB, row["subject"].asText())
    }

    private fun pending(subject: String): UUID = store.request(
        subject,
        ElevationRequest.validate(
            "Repair a protected account for issue triage",
            "#18908",
            listOf("ROLE_LEGAL_OFFICER"),
            "READ",
        ),
        requireApproval = true,
        ttl = Duration.ofMinutes(60),
        username = "$subject-name",
    ).id

    private fun logged(id: UUID, event: String, actor: String): Long = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = ? AND event = ? AND actor_subject = ?",
        ).use {
            it.setObject(1, id)
            it.setString(2, event)
            it.setString(3, actor)
            it.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

    private fun get(path: String) =
        client.send(HttpRequest.newBuilder(URI.create("$api$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun post(path: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$api$path")).POST(HttpRequest.BodyPublishers.noBody()).build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
