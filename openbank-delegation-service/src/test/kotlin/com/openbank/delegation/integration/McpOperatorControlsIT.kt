// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.integration

import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * ADR-0384 D4 over real HTTP and a real Postgres: the SQL of every operator write, the outbox rows
 * it commits in the same transaction (ADR-0384 D2), and maker != checker as the server enforces it.
 * Ordered: alice and bob are two operators, and a maker-checker flow needs both in sequence.
 */
@QuarkusTest
@TestProfile(McpOperatorControlsIT.Profile::class)
@QuarkusTestResource(McpOperatorControlsIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class McpOperatorControlsIT {
    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf("openbank.delegation.mcp-jkt-ref-key" to "it-only-jkt-ref-key-0123456789abcdef")
    }

    class InMemoryKafka : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> = InMemoryConnector.switchOutgoingChannelsToInMemory(
            "delegation-events-out",
            "payment-proposal-events-out",
            "mcp-client-events-out",
        ) + mapOf("openbank.outbox.dispatch-enabled" to "false")

        override fun stop() = InMemoryConnector.clear()
    }

    private fun jdbc(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun seed(seq: Int, party: UUID, client: String): Pair<UUID, UUID> {
        val connection = UUID.randomUUID()
        val grant = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                INSERT INTO mcp_connect_requests
                    (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                     challenge_id, context_sha256, code_binding_ref, staged_at, refresh_family_ref,
                     connection_id, activated_at, grant_valid_until)
                VALUES (?, ?, ?, ?, 'localhost', 'https://mcp.test/customer/mcp', ARRAY['openid'],
                        now() + interval '1 hour', gen_random_uuid(), ?, ?, now() - interval '1 minute',
                        ?, ?, now() - interval '30 seconds', now() + interval '1 day')
                """.trimIndent(),
            ).use { s ->
                s.setString(1, hex(seq, 'a'))
                s.setObject(2, party)
                s.setString(3, client)
                s.setString(4, JKT)
                s.setString(5, hex(seq, 'b'))
                s.setString(6, hex(seq, 'c'))
                s.setString(7, hex(seq, 'd'))
                s.setObject(8, connection)
                s.executeUpdate()
            }
            c.prepareStatement(
                """
                INSERT INTO delegation_grants
                    (id, grantor_party_id, grantee_party_id, grantee_type, grantee_client_id, grantee_key_thumbprint,
                     resource_type, resource_id, valid_from, valid_to, status, mcp_connection_id)
                VALUES (?, ?, ?, 'MCP_CLIENT', ?, ?, 'ACCOUNT', ?, now() - interval '1 day',
                        now() + interval '1 day', 'ACTIVE', ?)
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, grant)
                s.setObject(2, party)
                s.setObject(3, DelegationGrant.mcpClientGranteeId(client))
                s.setString(4, client)
                s.setString(5, JKT)
                s.setObject(6, UUID.randomUUID())
                s.setObject(7, connection)
                s.executeUpdate()
            }
            c.prepareStatement(
                "INSERT INTO delegation_capabilities (grant_id, capability) VALUES (?, 'ACCOUNT_READ_BALANCES')",
            )
                .use { s ->
                    s.setObject(1, grant)
                    s.executeUpdate()
                }
        }
        return connection to grant
    }

    private fun hex(seq: Int, fill: Char) = seq.toString().padStart(4, '0') + fill.toString().repeat(60)

    private fun outbox(type: String): List<String> = jdbc().use { c ->
        c.prepareStatement("SELECT payload FROM delegation_outbox WHERE event_type = ? ORDER BY id").use { s ->
            s.setString(1, type)
            s.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
        }
    }

    private fun grantStatus(grant: UUID): String = jdbc().use { c ->
        c.prepareStatement("SELECT status FROM delegation_grants WHERE id = ?").use { s ->
            s.setObject(1, grant)
            s.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }
    }

    @Test
    @Order(1)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "alice")])
    fun `operator revoke closes one connection and emits a minimised lifecycle event`() {
        seeded = listOf(seed(1, PARTY_A, CLIENT), seed(2, PARTY_B, CLIENT))
        val (connection, grant) = seeded[0]

        given().contentType(ContentType.JSON).body("""{"reasonCode":"SUSPECTED_ABUSE"}""")
            .post("/api/v1/delegations/mcp-operator/connections/$connection/revoke")
            .then().statusCode(200).body("revokedGrants", equalTo(1))
        given().contentType(ContentType.JSON).body("""{"reasonCode":"SUSPECTED_ABUSE"}""")
            .post("/api/v1/delegations/mcp-operator/connections/$connection/revoke")
            .then().statusCode(200).body("revokedGrants", equalTo(0))

        assertThat(grantStatus(grant)).isEqualTo("REVOKED")
        val events = outbox("McpClientGrantRevoked")
        assertThat(events).hasSize(1)
        assertThat(events.single()).contains("\"reasonCode\":\"operator\"", "\"jktRef\":\"").doesNotContain(JKT)
        assertThat(outbox("DelegationRevoked")).isEmpty()

        given().queryParam("partyId", PARTY_A.toString()).get("/api/v1/delegations/mcp-operator/connections")
            .then().statusCode(200)
            .body("connections[0].status", equalTo("REVOKED"))
            .body("connections[0].revokedByKind", equalTo("OPERATOR"))
    }

    @Test
    @Order(2)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "alice")])
    fun `alice pulls the kill switch alone and proposes the lift`() {
        given().contentType(ContentType.JSON).body("""{"reasonCode":"SUSPECTED_ABUSE"}""")
            .post("/api/v1/delegations/mcp-operator/clients/$CLIENT/suspend")
            .then().statusCode(200).body("state", equalTo("SUSPENDED")).body("changed", equalTo(true))
        assertThat(outbox("McpClientSuspended")).hasSize(1)

        reviewId = given().queryParam("state", "OPEN").get("/api/v1/delegations/mcp-operator/breakglass-reviews")
            .then().statusCode(200).extract().path<String>("[0].id")
        given().contentType(ContentType.JSON).body("""{"outcome":"CONFIRMED"}""")
            .post("/api/v1/delegations/mcp-operator/breakglass-reviews/$reviewId/close")
            .then().statusCode(403)

        approvalId = given().contentType(ContentType.JSON).header("X-Request-ID", "lift-1")
            .body("""{"reasonCode":"INCIDENT_RESOLVED"}""")
            .post("/api/v1/delegations/mcp-operator/clients/$CLIENT/unsuspend-requests")
            .then().statusCode(202).body("state", equalTo("PROPOSED")).extract().path("id")
        given().contentType(ContentType.JSON).body("""{"approve":true,"reason":"self"}""")
            .post("/api/v1/delegations/mcp-operator/action-approvals/$approvalId/decision")
            .then().statusCode(403)

        given().get("/api/v1/delegations/mcp-operator/clients").then().statusCode(200)
            .body("clients.find { it.clientId == '$CLIENT' }.suspensionState", equalTo("SUSPENDED"))
    }

    @Test
    @Order(3)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "bob")])
    fun `bob reviews the stop, lifts it, and proposes a bulk revoke`() {
        given().contentType(ContentType.JSON).body("""{"outcome":"CONFIRMED"}""")
            .post("/api/v1/delegations/mcp-operator/breakglass-reviews/$reviewId/close")
            .then().statusCode(200).body("state", equalTo("CONFIRMED"))
        given().contentType(ContentType.JSON).body("""{"approve":true,"reason":"verified"}""")
            .post("/api/v1/delegations/mcp-operator/action-approvals/$approvalId/decision")
            .then().statusCode(200).body("state", equalTo("EXECUTED"))
        assertThat(outbox("McpClientUnsuspended")).hasSize(1)

        approvalId = given().contentType(ContentType.JSON).header("X-Request-ID", "bulk-1")
            .body("""{"reasonCode":"CLIENT_COMPROMISED"}""")
            .post("/api/v1/delegations/mcp-operator/clients/$CLIENT/bulk-revoke-requests")
            .then().statusCode(202).extract().path("id")
        assertThat(grantStatus(seeded[1].second)).isEqualTo("ACTIVE")
    }

    @Test
    @Order(4)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "alice")])
    fun `alice approves the bulk revoke and every remaining grant of the client closes`() {
        given().contentType(ContentType.JSON).body("""{"approve":true,"reason":"confirmed compromise"}""")
            .post("/api/v1/delegations/mcp-operator/action-approvals/$approvalId/decision")
            .then().statusCode(200).body("state", equalTo("EXECUTED"))

        assertThat(grantStatus(seeded[1].second)).isEqualTo("REVOKED")
        assertThat(
            outbox("McpClientGrantRevoked"),
        ).hasSize(2).last().asString().contains("\"reasonCode\":\"client_bulk_revoke\"")
    }

    @Test
    @Order(5)
    @TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "service-account-openbank-services")])
    fun `a service account is refused in code even with an advisory policy`() {
        given().contentType(ContentType.JSON).body("""{"reasonCode":"SUSPECTED_ABUSE"}""")
            .post("/api/v1/delegations/mcp-operator/clients/$CLIENT/suspend")
            .then().statusCode(403)
    }

    @Test
    @Order(6)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "alice")])
    fun `every operator write committed its audit record in the same transaction`() {
        val operations = outbox("McpOperatorActionRecorded")
            .map { Regex("\"operation\":\"([^\"]+)\"").find(it)!!.groupValues[1] }
        assertThat(operations).contains(
            "delegation.operatorRevoke",
            "breakglass.mcpClientSuspend",
            "delegation.mcpClientUnsuspend.propose",
            "delegation.mcpBreakglassReview.close",
            "delegation.mcpClientAction.decide",
            "delegation.mcpClientBulkRevoke.propose",
        )
    }

    @Test
    @Order(7)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "preferred_username", value = "alice")])
    fun `delegation check never answers for an MCP grant, so it cannot bypass the kill switch`() {
        val (_, grant) = seed(3, PARTY_C, CHECK_CLIENT)
        val resource = jdbc().use { c ->
            c.prepareStatement("SELECT resource_id FROM delegation_grants WHERE id = ?").use { s ->
                s.setObject(1, grant)
                s.executeQuery().use { rs ->
                    rs.next()
                    rs.getObject(1, UUID::class.java)
                }
            }
        }
        given().contentType(ContentType.JSON).body("""{"reasonCode":"SUSPECTED_ABUSE"}""")
            .post("/api/v1/delegations/mcp-operator/clients/$CHECK_CLIENT/suspend").then().statusCode(200)
        fun check(grantee: UUID) = given().contentType(ContentType.JSON).body(
            mapOf(
                "granteePartyId" to grantee.toString(),
                "resourceType" to "ACCOUNT",
                "resourceId" to resource.toString(),
                "capability" to "ACCOUNT_READ_BALANCES",
            ),
        ).post("/api/v1/delegations/check").then().statusCode(200)
        check(DelegationGrant.mcpClientGranteeId(CHECK_CLIENT)).body("granted", equalTo(false))
        // Must-allow control: the same row as a PARTY grant IS covered, so the refusal above is the
        // MCP exclusion and not a query that answers "no" to everything.
        jdbc().use { c ->
            c.prepareStatement(
                "UPDATE delegation_grants SET grantee_type = 'PARTY', grantee_client_id = NULL, " +
                    "grantee_key_thumbprint = NULL, mcp_connection_id = NULL, grantee_party_id = ? WHERE id = ?",
            ).use { s ->
                s.setObject(1, PARTY_GRANTEE)
                s.setObject(2, grant)
                s.executeUpdate()
            }
        }
        check(PARTY_GRANTEE).body("granted", equalTo(true))
    }

    companion object {
        const val CHECK_CLIENT = "mcp-it-check-client"
        val PARTY_C: UUID = UUID.fromString("c4c4c4c4-0000-4000-8000-00000000000c")
        val PARTY_GRANTEE: UUID = UUID.fromString("c4c4c4c4-0000-4000-8000-0000000000ee")
        const val CLIENT = "mcp-it-client"
        val JKT = "J".repeat(43)
        val PARTY_A: UUID = UUID.fromString("c4c4c4c4-0000-4000-8000-00000000000a")
        val PARTY_B: UUID = UUID.fromString("c4c4c4c4-0000-4000-8000-00000000000b")
        var seeded: List<Pair<UUID, UUID>> = emptyList()
        var reviewId: String = ""
        var approvalId: String = ""
    }
}
