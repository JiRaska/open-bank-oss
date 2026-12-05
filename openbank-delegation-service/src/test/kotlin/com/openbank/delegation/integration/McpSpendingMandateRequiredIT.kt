// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * ADR-0400 D4/D6 with `openbank.delegation.mcp-mandate.required=true`: a grant without a mandate
 * cannot propose, and its first mandate cannot be created without SCA.
 */
@QuarkusTest
@TestProfile(McpSpendingMandateRequiredIT.RequiredProfile::class)
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
class McpSpendingMandateRequiredIT {

    class RequiredProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.delegation.mcp-connect-enabled" to "true",
            "openbank.delegation.mcp-mandate.required" to "true",
        )
    }

    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the first mandate on a grant is refused without SCA`() {
        val grant = seedGrant()
        given().contentType(ContentType.JSON).header(HDR, party)
            .body(mapOf("currency" to "CZK", "maxPerPayment" to 100, "payeePolicy" to "KNOWN_PAYEES"))
            .put("/api/v1/delegations/mcp/grants/$grant/spending-mandate")
            .then().statusCode(403).body("code", equalTo("MANDATE_WIDENING_REQUIRES_SCA"))
        assertThat(mandateCount(grant)).isZero()
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `a grant without a mandate cannot propose once a mandate is required`() {
        seedGrant()
        given().contentType(ContentType.JSON).header("Idempotency-Key", UUID.randomUUID().toString()).body(
            mapOf(
                "partyId" to party.toString(), "mcpClientId" to CLIENT, "keyThumbprint" to JKT,
                "operationType" to "DOMESTIC_PAYMENT", "debtorAccountId" to account.toString(),
                "creditorIban" to "CZ6508000000192000145399", "creditorName" to "Payee",
                "amount" to "10.00", "currency" to "CZK",
            ),
        ).post("/api/v1/payment-proposals").then()
            .statusCode(422).body("violations[0].code", equalTo("MANDATE_REQUIRED"))
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the edge without a customer header is refused on every mandate method`() {
        val grant = seedGrant()
        mandateCalls(grant, header = null).forEach { (method, status) ->
            assertThat(status).describedAs("$method without the header").isEqualTo(HTTP_FORBIDDEN)
        }
        assertThat(mandateRows(grant)).isZero()
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `a non-edge caller relaying a customer header is refused on every mandate method`() {
        val grant = seedGrant()
        mandateCalls(grant, header = party).forEach { (method, status) ->
            assertThat(status).describedAs("$method from a non-edge caller").isEqualTo(HTTP_FORBIDDEN)
        }
        assertThat(mandateRows(grant)).isZero()
    }

    /** GET, PUT and DELETE on the grant's mandate; returns each method's HTTP status. */
    private fun mandateCalls(grant: UUID, header: UUID?): List<Pair<String, Int>> {
        val path = "/api/v1/delegations/mcp/grants/$grant/spending-mandate"
        fun request() = given().contentType(ContentType.JSON).let { r -> header?.let { r.header(HDR, it) } ?: r }
        val body = mapOf("currency" to "CZK", "maxPerPayment" to 100, "payeePolicy" to "KNOWN_PAYEES")
        return listOf(
            "GET" to request().get(path).statusCode(),
            "PUT" to request().body(body).put(path).statusCode(),
            "DELETE" to request().delete(path).statusCode(),
        )
    }

    /** Closing the connection closes its statement and result set; kept flat for detekt. */
    private fun mandateRows(grant: UUID): Int {
        val c = jdbc()
        try {
            val query = c.prepareStatement("select count(*) from mcp_spending_mandates where grant_id = ?")
            query.setObject(1, grant)
            val rows = query.executeQuery()
            return if (rows.next()) rows.getInt(1) else 0
        } finally {
            c.close()
        }
    }

    private fun seedGrant(): UUID {
        val id = UUID.randomUUID()
        jdbc().use { c ->
            c.createStatement().executeUpdate(
                """
                insert into delegation_grants
                    (id, grantor_party_id, grantee_party_id, resource_type, resource_id, valid_from, status,
                     grantee_type, grantee_client_id, grantee_key_thumbprint)
                values ('$id', '$party', '${DelegationGrant.mcpClientGranteeId(CLIENT)}', 'ACCOUNT', '$account',
                        now() - interval '1 day', 'ACTIVE', 'MCP_CLIENT', '$CLIENT', '$JKT')
                """.trimIndent(),
            )
            c.createStatement().executeUpdate(
                "insert into delegation_capabilities (grant_id, capability) values ('$id', 'ACCOUNT_PROPOSE_PAYMENT')",
            )
        }
        return id
    }

    private fun mandateCount(grant: UUID): Int = jdbc().use { c ->
        c.createStatement().executeQuery("select count(*) from mcp_spending_mandates where grant_id = '$grant'").use {
            it.next()
            it.getInt(1)
        }
    }

    private fun jdbc(): Connection = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    private companion object {
        const val MCP = "service-account-openbank-mcp"
        const val EDGE = "service-account-openbank-edge"
        const val SUB = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"
        const val HDR = "X-Customer-Party-Id"
        const val HTTP_FORBIDDEN = 403
        const val CLIENT = "mcp-hosted-reference"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
    }
}
