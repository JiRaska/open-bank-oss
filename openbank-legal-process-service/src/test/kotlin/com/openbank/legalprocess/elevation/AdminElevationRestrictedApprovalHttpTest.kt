// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.LegalInboxDatabase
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

private const val CHECKER_SUB = "restricted-checker-sub"
private const val MAKER_SUB = "restricted-maker-sub"
private const val CASE_ID = "11111111-2222-4333-8444-555555555555"
private const val RESTRICTED = """{"restricted":true,"caseId":"$CASE_ID"}"""
private const val ORDINARY = """{"restricted":false}"""

/**
 * ADR-0406 D7 in the sandbox shape (ordinary approval off): the second person is told that a request
 * is restricted, must acknowledge it to approve, and can reject it.
 */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationRestrictedApprovalHttpTest {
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
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `the second admin sees what the request is, even where ordinary approval is off`() {
        val id = pending(restricted = true)
        pending(restricted = false, subject = "ordinary-maker-sub")

        val row = json.readTree(send("/pending", null, "GET").body()).single()
        assertEquals(id.toString(), row["id"].asText(), "an ordinary request needs nobody here")
        assertEquals(true, row["restricted"].asBoolean())
        assertEquals("READ", row["access"].asText())
        assertEquals("#18800", row["ticketRef"].asText())
        assertEquals(listOf("ROLE_LEGAL_OFFICER"), row["roles"].map { it.asText() })
        assertEquals(false, row["requestedByCaller"].asBoolean())
        assertEquals(CASE_ID, row["caseId"].asText())
        assertEquals("Review a restricted seizure for issue triage", row["reason"].asText())
    }

    @Test
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `approval without the acknowledgement is a 409 and grants nothing`() = refused(null, "", "{}")

    @Test
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `approval must repeat the exact single case as well as the restricted flag`() = refused(
        ORDINARY,
        """{"restricted":true}""",
        """{"restricted":true,"caseId":"${UUID.randomUUID()}"}""",
    )

    @Test
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `approval with the acknowledgement grants it`() {
        val id = pending(restricted = true)
        val approved = send("/$id/approve", RESTRICTED)
        assertEquals(200, approved.statusCode(), approved.body())
        assertNotNull(store.live(MAKER_SUB))
    }

    @Test
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `the second admin rejects a restricted request, but there is no ordinary one to reject`() {
        val id = pending(restricted = true)
        val ordinary = pending(restricted = false, subject = "ordinary-maker-sub")
        assertEquals(200, send("/$id/reject", null).statusCode())
        assertNull(store.current(MAKER_SUB))
        assertEquals(1L, logged(id, "REJECTED", CHECKER_SUB))
        assertNull(verifyChainAgainstCommittedOutbox(), "a restricted rejection keeps the chain")
        assertEquals(409, send("/$id/approve", RESTRICTED).statusCode(), "a rejected request cannot be approved")
        assertEquals(404, send("/$ordinary/reject", null).statusCode())
        assertEquals(404, send("/$ordinary/approve", ORDINARY).statusCode())
    }

    @Test
    @TestSecurity(user = "restricted-maker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = MAKER_SUB),
            Claim(key = "preferred_username", value = "restricted-maker"),
        ],
    )
    fun `the requester cannot approve their own, even acknowledging it`() = refused(RESTRICTED)

    @Test
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `an expired restricted request is gone from the inbox, and acknowledging or rejecting it only closes it`() {
        for ((decision, body) in listOf("approve" to RESTRICTED, "approve" to null, "reject" to null)) {
            val id = pending(restricted = true)
            backdate(id)
            assertEquals(0, json.readTree(send("/pending", null, "GET").body()).size())
            assertEquals(409, send("/$id/$decision", body).statusCode(), "$decision $body")
            assertNull(store.live(MAKER_SUB))
            assertNull(store.current(MAKER_SUB))
            assertEquals(1L, logged(id, "ENDED", "system:expiry"))
            assertEquals(0L, logged(id, "REJECTED", CHECKER_SUB) + logged(id, "APPROVED", CHECKER_SUB))
        }
        assertNull(verifyChainAgainstCommittedOutbox())
    }

    @Test
    @TestSecurity(user = "restricted-checker", roles = [ROLE_ADMIN])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = CHECKER_SUB),
            Claim(key = "preferred_username", value = "restricted-checker"),
        ],
    )
    fun `an approval that is malformed or not JSON is refused and grants nothing`() {
        val id = pending(restricted = true)
        assertEquals(400, send("/$id/approve", """{"restricted":""").statusCode())
        assertEquals(415, send("/$id/approve", RESTRICTED, contentType = "text/plain").statusCode())
        assertNull(store.live(MAKER_SUB))
    }

    /** The injected store asks audit-service for the external head, which no test here runs. */
    private fun verifyChainAgainstCommittedOutbox(): Long? =
        PostgresAdminElevationStore(dataSource, ::committedAnchor).verifyChain()

    private fun committedAnchor(): AdminElevationAnchor? = dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT seq, hash FROM legal_admin_elevation_anchor_outbox ORDER BY seq DESC LIMIT 1",
            ).use { it.toAnchor() }
        }
    }

    private fun ResultSet.toAnchor(): AdminElevationAnchor? =
        if (next()) AdminElevationAnchor(getLong(1), getString(2)) else null

    private fun backdate(id: UUID) = dataSource.connection.use { db ->
        db.prepareStatement(
            "UPDATE legal_admin_elevation SET requested_at = now() - interval '61 minutes' WHERE elevation_id = ?",
        ).use {
            it.setObject(1, id)
            assertEquals(1, it.executeUpdate())
        }
    }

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

    private fun refused(vararg bodies: String?) {
        val id = pending(restricted = true)
        for (body in bodies) assertEquals(409, send("/$id/approve", body).statusCode(), "body: $body")
        assertNull(store.live(MAKER_SUB))
        assertEquals(ElevationStatus.PENDING_APPROVAL, store.current(MAKER_SUB)?.status)
    }

    private fun pending(restricted: Boolean, subject: String = MAKER_SUB): UUID {
        val request = ElevationRequest.validate(
            "Review a restricted seizure for issue triage",
            "#18800",
            listOf("ROLE_LEGAL_OFFICER"),
            "READ",
            restricted,
            UUID.fromString(CASE_ID).takeIf { restricted },
        )
        return store.request(subject, request, requireApproval = true, ttl = Duration.ofMinutes(30)).id
    }

    private fun send(
        path: String,
        body: String?,
        method: String = "POST",
        contentType: String = "application/json",
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("$api$path"))
        if (body != null) request.header("Content-Type", contentType)
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        return client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }
}
