// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.customer.DpopTestProofs
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import org.jose4j.jwt.JwtClaims
import org.jose4j.jwt.NumericDate
import org.junit.jupiter.api.Test
import java.security.PrivateKey

/**
 * Tenant resolution with REAL signed tokens and real OIDC tenants (no token-source swap): the staff
 * default tenant and the customers tenant each verify against their own key, and
 * `quarkus.oidc.resolve-tenants-with-issuer` selects between them by `iss`.
 *
 * Measured fact this pins: Quarkus's issuer resolver answers "no tenant" for an issuer it does not
 * know, and the request then FALLS BACK to the default (staff) tenant. What keeps a foreign or
 * forged issuer out is that tenant's own signature AND issuer check — so both are asserted, with a
 * third-issuer token signed by the STAFF key (would pass a signature-only check) and a
 * customers-issuer token signed by the staff key (a forged tenant selection). Audience is a separate
 * axis pinned here too (#17835): the customers tenant must accept ONLY tokens minted for
 * `openbank-mcp-service`, refused at the tenant layer before any customer-branch logic runs.
 */
@QuarkusTest
@TestProfile(McpCustomerTenantResolutionIT.RealTenants::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpCustomerTenantResolutionIT {

    class RealTenants : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.oidc.tenant-enabled" to "true",
            // Empty = unset (SmallRye): no discovery against a Keycloak, the tenants verify locally.
            "quarkus.oidc.auth-server-url" to "",
            // An unset auth-server-url would otherwise start a Keycloak Dev Services container, and this
            // profile's distinct config then starts the rest (Kafka) too. Postgres comes from the
            // test resource, not Dev Services, so none is needed.
            "quarkus.devservices.enabled" to "false",
            "quarkus.oidc.customers.auth-server-url" to "",
            "quarkus.oidc.public-key" to OidcItKeys.publicKeyConfig("staff"),
            "quarkus.oidc.token.issuer" to "https://kc.test.example/realms/openbank",
            "quarkus.oidc.resolve-tenants-with-issuer" to "true",
            "quarkus.oidc.customers.tenant-enabled" to "true",
            "quarkus.oidc.customers.public-key" to OidcItKeys.publicKeyConfig("customers"),
            "mcp.customer.enabled" to "true",
            "mcp.customer.shared-store" to "memory",
            "mcp.customer.issuer" to "https://kc.test.example/realms/openbank-customers",
            "mcp.customer.allowlist" to "classpath:test-mcp-client-allowlist.yaml",
        ) + GatewayTls.listener()

        override fun testResources() = GatewayTls.resources
    }

    private fun sign(
        key: PrivateKey,
        iss: String,
        sub: String = "agent:test-agent",
        cnfJkt: String? = null,
        aud: String = MCP_AUDIENCE,
    ): String {
        val claims = JwtClaims()
        cnfJkt?.let { claims.setClaim("cnf", mapOf("jkt" to it)) }
        claims.issuer = iss
        claims.subject = sub
        claims.setAudience(aud)
        claims.setStringClaim("consent_id", "11111111-1111-1111-1111-111111111111")
        claims.setStringClaim("azp", "mcp-local-test")
        claims.issuedAt = NumericDate.now()
        claims.setExpirationTimeMinutesInTheFuture(5f)
        val jws = JsonWebSignature()
        jws.payload = claims.toJson()
        jws.algorithmHeaderValue = AlgorithmIdentifiers.RSA_USING_SHA256
        jws.key = key
        return jws.compactSerialization
    }

    private fun list(token: String) = given().contentType(ContentType.JSON)
        .header("Authorization", "Bearer $token")
        .body("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
        .post("/mcp").then()

    private val staffKey get() = OidcItKeys.pair("staff").private

    @Test
    fun `control - a staff token signed by the staff key is accepted by the real staff tenant`() {
        val tools = list(
            sign(staffKey, STAFF),
        ).statusCode(200).extract().jsonPath().getList<String>("result.tools.name")
        assertThat(tools).isNotEmpty
    }

    @Test
    fun `a token from a third issuer signed by an unknown key is refused`() {
        list(sign(OidcItKeys.pair("third").private, THIRD)).statusCode(401)
    }

    @Test
    fun `a third-issuer token signed by the STAFF key is refused - the fallback tenant checks iss`() {
        list(sign(staffKey, THIRD)).statusCode(401)
    }

    @Test
    fun `a customers-issuer token signed by the staff key is refused by the customers tenant`() {
        list(sign(staffKey, CUSTOMERS, sub = "c0ffee00-0000-0000-0000-000000000001")).statusCode(401)
    }

    @Test
    fun `a token signed by the real customers key passes the tenant and reaches the customer branch`() {
        val dpopKey = DpopTestProofs.newKey()
        val token = sign(
            OidcItKeys.pair("customers").private,
            CUSTOMERS,
            sub = "c0ffee00-0000-0000-0000-000000000001",
            cnfJkt = DpopTestProofs.jkt(dpopKey),
        )
        // Bound to the URL THIS request hits, so the tenant's own DPoP check (authorization-scheme
        // DPoP) passes; the customer branch then checks htu against the PUBLISHED resource and refuses.
        // The customer root over the mTLS listener with a Host other than the published one: the
        // tenant's check (htu == absoluteURI) passes, the branch's (htu == published resource) refuses.
        val proof = DpopTestProofs.proof(dpopKey, htu = "https://other.test.example/customer/mcp", token = token)
        val challenge = GatewayTls.spec().contentType(ContentType.JSON)
            .header("Host", "other.test.example")
            .header("Authorization", "DPoP $token")
            .header("DPoP", proof)
            .body("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            .post("/customer/mcp").then()
            .statusCode(401)
            .extract().header("WWW-Authenticate")
        // Only the customer branch emits resource_metadata; a tenant-level rejection would not.
        assertThat(challenge).startsWith("DPoP").contains("invalid_dpop_proof").contains("resource_metadata=")
    }

    /**
     * The branch-reach request above with the token's `aud` as the ONLY variable: real customers key,
     * `iss = CUSTOMERS`, shaped customer subject, correct `cnf.jkt` + DPoP proof, POST `/customer/mcp`
     * over the mTLS listener. Always a 401 — the assertion lives in what the challenge says:
     * `resource_metadata=` present means the OIDC tenant ACCEPTED the token and the customer branch
     * refused it (htu mismatch); absent means the tenant itself refused, before any branch logic ran.
     */
    private fun customerRootChallengeWithAudience(aud: String): String {
        val dpopKey = DpopTestProofs.newKey()
        val token = sign(
            OidcItKeys.pair("customers").private,
            CUSTOMERS,
            sub = "c0ffee00-0000-0000-0000-000000000001",
            cnfJkt = DpopTestProofs.jkt(dpopKey),
            aud = aud,
        )
        val proof = DpopTestProofs.proof(dpopKey, htu = "https://other.test.example/customer/mcp", token = token)
        return GatewayTls.spec().contentType(ContentType.JSON)
            .header("Host", "other.test.example")
            .header("Authorization", "DPoP $token")
            .header("DPoP", proof)
            .body("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            .post("/customer/mcp").then()
            .statusCode(401)
            .extract().header("WWW-Authenticate")
    }

    @Test
    fun `a customers token minted for a DIFFERENT audience is refused by the tenant`() {
        // RFC 8707 (#17835): `openbank-edge` is the audience a plain openbank-app customer token
        // actually carries — the real attack token for `/customer/mcp`: validly signed, right issuer,
        // correct DPoP binding, but never minted for this resource. With
        // `quarkus.oidc.customers.token.audience` set, the OIDC TENANT layer must refuse it before any
        // branch logic runs (the rejected-before-the-policy-call property #19151 pinned for
        // customer-edge), so the challenge must NOT carry resource_metadata=. This test FAILS until
        // the config key ships — that failure is the live vulnerability, recorded.
        assertThat(customerRootChallengeWithAudience("openbank-edge"))
            .doesNotContain("resource_metadata=")
    }

    @Test
    fun `control - the identical request with the MCP audience reaches the customer branch`() {
        // Pairs with the wrong-audience case: byte-identical request apart from `aud`, so its challenge
        // DOES carry resource_metadata= (tenant accepts, branch refuses on htu). Proves the refusal
        // above discriminates AUDIENCE, not DPoP/mTLS/issuer wiring.
        assertThat(customerRootChallengeWithAudience(MCP_AUDIENCE)).contains("resource_metadata=")
    }

    @Test
    fun `a validly signed customers-realm token sent as Bearer to the staff root executes no tool`() {
        // Signature and issuer are both genuine for the customers tenant, and the subject is shaped
        // like an agent token with consent_id and the MCP audience: everything the staff agent path
        // reads. Measured: this stays green with CallerContextResolver's issuer check removed, so the
        // refusal comes from the OIDC layer before the resolver runs (the customers tenant takes only
        // `DPoP`). The resolver check is defence in depth that this input cannot reach; this case
        // pins the outcome at the staff root, not that particular guard.
        val token = sign(OidcItKeys.pair("customers").private, CUSTOMERS)
        val resp = given().contentType(ContentType.JSON)
            .header("Authorization", "Bearer $token")
            .body("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_consents","arguments":{}}}""")
            .post("/mcp").then().extract()
        val body = resp.body().asString()
        if (resp.statusCode() != 401) {
            assertThat(resp.statusCode()).`as`(body).isEqualTo(200)
            val path = resp.jsonPath()
            val refused = path.get<Any?>("error") != null || path.getBoolean("result.isError")
            assertThat(refused).`as`("customers-realm Bearer must not execute a staff tool: %s", body).isTrue()
            assertThat(body).doesNotContain("agent:test-agent")
        }
    }

    @Test
    fun `a genuine customers-realm token on the staff root never reaches the staff tools`() {
        // #16590: signed by the REAL customers key, so the tenant layer may accept it; whatever the
        // tenant does, the staff root must refuse it with 401 and never list a staff tool.
        val dpopKey = DpopTestProofs.newKey()
        val token = sign(
            OidcItKeys.pair("customers").private,
            CUSTOMERS,
            cnfJkt = DpopTestProofs.jkt(dpopKey),
        )
        list(token).statusCode(401)
        given().contentType(ContentType.JSON)
            .header("Authorization", "DPoP $token")
            .header("DPoP", DpopTestProofs.proof(dpopKey, htu = "http://localhost/mcp", token = token))
            .body("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            .post("/mcp").then().statusCode(401)
    }

    // The ADMITTED-end-to-end case needs the published https URL, which only the mTLS listener
    // yields without proxy forwarding (owner decision 2026-11-21): McpGatewayMtlsIT holds it.

    private companion object {
        const val STAFF = "https://kc.test.example/realms/openbank"
        const val CUSTOMERS = "https://kc.test.example/realms/openbank-customers"
        const val THIRD = "https://idp.attacker.example/realms/openbank"

        /** The audience every fixture token carries by default; the real realm issues it via the
         *  `mcp-service-audience` mapper on all six active MCP clients (#17835). */
        const val MCP_AUDIENCE = "openbank-mcp-service"
    }
}
