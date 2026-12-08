// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.audit.AuditResult
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.customer.DpopTestProofs
import com.openbank.mcp.infrastructure.oauth.HostedMcpDispatch
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission
import com.openbank.mcp.infrastructure.oauth.HostedOAuthComplete
import com.openbank.mcp.infrastructure.oauth.HostedOAuthRuntimeProducer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * ADR-0383 D1/D2 + ADR-0385 D1 over real HTTP through the real CDI graph, with the customer channel
 * ON. Each negative test was also run with its guard removed and went red (PR evidence).
 */
@QuarkusTest
@TestProfile(McpCustomerChannelIT.CustomerOn::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpCustomerChannelIT {

    /** Literals only: a profile loads in a different classloader from the test class (CLAUDE.md). */
    class CustomerOn : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "mcp.customer.enabled" to "true",
            "mcp.customer.shared-store" to "memory",
            "mcp.customer.issuer" to "https://kc.test.example/realms/openbank-customers",
            "mcp.customer.allowlist" to "classpath:test-mcp-client-allowlist.yaml",
            "quarkus.http.auth.permission.hosted-mcp.paths" to "/customer/hosted-mcp",
            "quarkus.http.auth.permission.hosted-mcp.policy" to "permit",
            "quarkus.http.auth.permission.hosted-mcp.auth-mechanism" to "hosted-mcp",
            // Every test below spends this window; the throttle test uses its own subject.
            "openbank.mcp.rate-limit.calls-per-minute" to "8",
        ) + GatewayTls.listener()

        override fun testResources() = GatewayTls.resources

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(CustomerTokenSource::class.java)
    }

    @Inject
    lateinit var recorder: RecordingAuditEventPublisher

    @Inject
    lateinit var limiter: com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter

    @Inject
    lateinit var meters: io.micrometer.core.instrument.MeterRegistry

    private val key = DpopTestProofs.newKey()

    @BeforeEach
    fun reset() {
        recorder.clear()
        CustomerTokenSource.claims = emptyMap()
    }

    private fun customerClaims(
        azp: String = "mcp-local-test",
        sub: String = CUSTOMER,
        extra: Map<String, Any?> = emptyMap(),
    ) = mapOf(
        "iss" to DpopTestProofs.ISSUER,
        "sub" to sub,
        "aud" to "openbank-mcp-service",
        "azp" to azp,
        "cnf" to mapOf("jkt" to DpopTestProofs.jkt(key)),
    ) + extra

    private fun post(body: String, proof: String? = DpopTestProofs.proof(key), scheme: String? = "DPoP") =
        GatewayTls.spec().contentType(ContentType.JSON)
            .header("Host", "mcp.test.example")
            .apply { scheme?.let { header("Authorization", "$it ${DpopTestProofs.ACCESS_TOKEN}") } }
            .apply { proof?.let { header("DPoP", it) } }
            .body(body).post("/customer/mcp").then()

    @Test
    fun `protected-resource metadata is published at both RFC 9728 locations`() {
        listOf(
            "/.well-known/oauth-protected-resource",
            "/.well-known/oauth-protected-resource/customer/mcp",
            "/.well-known/oauth-protected-resource/mcp",
        ).forEach { path ->
            GatewayTls.spec().get(path).then().statusCode(200)
                .body("resource", equalTo(DpopTestProofs.RESOURCE))
                .body("authorization_servers[0]", equalTo(DpopTestProofs.ISSUER))
                .body("dpop_bound_access_tokens_required", equalTo(true))
        }
    }

    @Test
    fun `the customer root and its metadata are not served on the plain-HTTP listener`() {
        CustomerTokenSource.claims = customerClaims()
        given().contentType(ContentType.JSON)
            .header("Authorization", "DPoP ${DpopTestProofs.ACCESS_TOKEN}")
            .header("DPoP", DpopTestProofs.proof(key))
            .body(LIST).post("/customer/mcp").then().statusCode(404)
        listOf("/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/customer/mcp")
            .forEach { given().get(it).then().statusCode(404) }
    }

    @Test
    fun `an unsupported protocol version cannot skip authentication on the customer root`() {
        // #16629 review: the version is refused only AFTER authentication, so the RFC 9728 401 wins.
        GatewayTls.spec().contentType(ContentType.JSON)
            .header("Host", "mcp.test.example")
            .header("MCP-Protocol-Version", "1999-01-01")
            .body(LIST).post("/customer/mcp").then()
            .statusCode(401)
            .header("WWW-Authenticate", containsString("DPoP"))
    }

    @Test
    fun `an unauthenticated call gets 401 pointing at the metadata, and no tools`() {
        post(LIST, proof = null, scheme = null)
            .statusCode(401)
            .header("WWW-Authenticate", containsString("DPoP"))
            .header(
                "WWW-Authenticate",
                containsString(
                    "resource_metadata=\"https://mcp.test.example/.well-known/oauth-protected-resource/customer/mcp\"",
                ),
            )
    }

    @Test
    fun `hosted credentials cannot use the direct route and the disabled hosted resource is absent`() {
        val opaque = "obat1_${"A".repeat(43)}"
        GatewayTls.spec().contentType(ContentType.JSON)
            .header("Host", "mcp.test.example")
            .header("Authorization", "Bearer $opaque")
            .body(LIST).post("/customer/mcp").then().statusCode(401)
        GatewayTls.spec().contentType(ContentType.JSON)
            .body(LIST).post("/customer/hosted-mcp").then().statusCode(404)
        GatewayTls.spec().get("/.well-known/oauth-protected-resource/customer/hosted-mcp").then().statusCode(404)
    }

    @Test
    fun `hosted resource advertises proposal scope when enabled`() {
        val runtime = mockk<HostedOAuthRuntimeProducer>()
        every { runtime.enabledVendors } returns setOf(HostedOAuthAdmission.Vendor.CHATGPT)
        every { runtime.proposalsEnabled } returns true
        QuarkusMock.installMockForType(runtime, HostedOAuthRuntimeProducer::class.java)

        GatewayTls.spec().get(HostedOAuthAdmission.METADATA_PATH).then().statusCode(200)
            .body(
                "scopes_supported",
                equalTo(listOf(HostedOAuthAdmission.OUTER_SCOPE, HostedOAuthAdmission.PROPOSAL_SCOPE)),
            )
        GatewayTls.spec().contentType(ContentType.JSON).body(LIST).post(HostedOAuthAdmission.RESOURCE_PATH)
            .then().statusCode(401)
            .header(
                "WWW-Authenticate",
                containsString("scope=\"${HostedOAuthAdmission.Scope.BALANCE_AND_PROPOSAL.wire}\""),
            )
    }

    @Test
    fun `enabled hosted resource advertises only facade and verifies opaque grant independently`() {
        val runtime = mockk<HostedOAuthRuntimeProducer>()
        val dispatch = mockk<HostedMcpDispatch>()
        every { runtime.enabledVendors } returns setOf(HostedOAuthAdmission.Vendor.CHATGPT)
        every { runtime.proposalsEnabled } returns false
        every { runtime.dispatch } returns dispatch
        coEvery { dispatch.dispatch(any(), any(), null) } returns HostedMcpDispatch.Outcome.Refused.INVALID_TOKEN
        QuarkusMock.installMockForType(runtime, HostedOAuthRuntimeProducer::class.java)

        GatewayTls.spec().get(HostedOAuthAdmission.METADATA_PATH).then().statusCode(200)
            .body("resource", equalTo(HostedOAuthAdmission.RESOURCE))
            .body("authorization_servers", equalTo(listOf(HostedOAuthComplete.ISSUER)))
            .body("bearer_methods_supported", equalTo(listOf("header")))
            .body("scopes_supported", equalTo(listOf(HostedOAuthAdmission.OUTER_SCOPE)))
        GatewayTls.spec().get("/.well-known/oauth-protected-resource/customer/mcp").then().statusCode(200)
            .body("authorization_servers", equalTo(listOf(DpopTestProofs.ISSUER)))
            .body("dpop_bound_access_tokens_required", equalTo(true))
        GatewayTls.spec().contentType(ContentType.JSON).body(LIST).post(HostedOAuthAdmission.RESOURCE_PATH)
            .then().statusCode(401).header(
                "WWW-Authenticate",
                containsString("scope=\"${HostedOAuthAdmission.OUTER_SCOPE}\""),
            )
        GatewayTls.spec().contentType(ContentType.JSON)
            .header("Authorization", "Bearer obat1_${"A".repeat(43)}")
            .body(LIST).post(HostedOAuthAdmission.RESOURCE_PATH).then().statusCode(401)
            .header("WWW-Authenticate", containsString("error=\"invalid_token\""))
        coVerify(exactly = 1) { dispatch.dispatch(any(), any(), null) }
    }

    @Test
    fun `an admitted customer reaches no tool and the refusal is audited under the customer`() {
        CustomerTokenSource.claims = customerClaims()
        post(LIST).statusCode(200).body("result.tools.size()", equalTo(0))
        post(CALL).statusCode(200).body("result.isError", equalTo(true))
        val call = recorder.events.last()
        assertThat(call.result).isEqualTo(AuditResult.DENIED)
        assertThat(call.actorId).isEqualTo(CUSTOMER)
    }

    @Test
    fun `a customer token shaped like an agent token never reaches the staff tools`() {
        CustomerTokenSource.claims = customerClaims(sub = "agent:test-agent", extra = mapOf("consent_id" to CONSENT))
        post(LIST).statusCode(200).body("result.tools.size()", equalTo(0))
    }

    @Test
    fun `control - a staff agent token still lists its charter tools with the channel on`() {
        CustomerTokenSource.claims = mapOf(
            "iss" to DpopTestProofs.STAFF_ISSUER,
            "sub" to "agent:test-agent",
            "aud" to "openbank-mcp-service",
            "consent_id" to CONSENT,
        )
        // The staff root, plain HTTP: the customer root is a separate path the staff path never shares.
        val tools = given().contentType(ContentType.JSON)
            .header("Authorization", "Bearer ${DpopTestProofs.ACCESS_TOKEN}")
            .body(LIST).post("/mcp").then().statusCode(200)
            .extract().jsonPath().getList<String>("result.tools.name")
        assertThat(tools).isNotEmpty
    }

    @Test
    fun `a staff agent token on the customer root is refused, never dispatched to the staff tools`() {
        CustomerTokenSource.claims = mapOf(
            "iss" to DpopTestProofs.STAFF_ISSUER,
            "sub" to "agent:test-agent",
            "aud" to "openbank-mcp-service",
            "consent_id" to CONSENT,
        )
        post(LIST, proof = null, scheme = "Bearer").statusCode(401)
            .header("WWW-Authenticate", containsString("resource_metadata="))
    }

    @Test
    fun `a customer token on the staff root is refused and pointed at the customer root`() {
        // #16590 defence in depth: refused at the door (401), not merely served as anonymous.
        CustomerTokenSource.claims = customerClaims(sub = "agent:test-agent", extra = mapOf("consent_id" to CONSENT))
        listOf("DPoP", "Bearer").forEach { scheme ->
            listOf(LIST, CALL).forEach { body ->
                given().contentType(ContentType.JSON)
                    .header("Authorization", "$scheme ${DpopTestProofs.ACCESS_TOKEN}")
                    .header("DPoP", DpopTestProofs.proof(key))
                    .body(body).post("/mcp").then().statusCode(401)
                    .header("WWW-Authenticate", containsString("/customer/mcp"))
            }
        }
    }

    @Test
    fun `a DPoP-scheme credential on the staff root is refused whatever its issuer`() {
        CustomerTokenSource.claims = mapOf(
            "iss" to DpopTestProofs.STAFF_ISSUER,
            "sub" to "agent:test-agent",
            "aud" to "openbank-mcp-service",
            "consent_id" to CONSENT,
        )
        given().contentType(ContentType.JSON)
            .header("Authorization", "DPoP ${DpopTestProofs.ACCESS_TOKEN}")
            .body(LIST).post("/mcp").then().statusCode(401)
            .header("WWW-Authenticate", containsString("/customer/mcp"))
    }

    @Test
    fun `a staff-realm token with customer-shaped claims and a valid proof is not admitted as a customer`() {
        CustomerTokenSource.claims = customerClaims() + ("iss" to DpopTestProofs.STAFF_ISSUER)
        // On the customer root a non-customers-realm token is refused outright (#16847).
        post(CALL).statusCode(401)
    }

    @Test
    fun `a call without a DPoP proof is refused with invalid_dpop_proof`() {
        CustomerTokenSource.claims = customerClaims()
        post(LIST, proof = null).statusCode(401).header("WWW-Authenticate", containsString("invalid_dpop_proof"))
    }

    @Test
    fun `an authenticated customer with a bad version gets the version 400, runs no tool, and spends the proof`() {
        CustomerTokenSource.claims = customerClaims()
        val proof = DpopTestProofs.proof(key)
        val badVersion = {
            GatewayTls.spec().contentType(ContentType.JSON)
                .header("Host", "mcp.test.example")
                .header("Authorization", "DPoP ${DpopTestProofs.ACCESS_TOKEN}")
                .header("DPoP", proof)
                .header("MCP-Protocol-Version", "1999-01-01")
                .body(CALL).post("/customer/mcp").then()
        }
        badVersion().statusCode(400).body("error.code", equalTo(-32600))
        // Admission ran (authentication first) but nothing was dispatched: no tool-call audit.
        assertThat(recorder.events).isEmpty()
        // Documented cost (McpCustomerBranch.handle KDoc): the admission consumed the proof's jti.
        post(LIST, proof = proof).statusCode(401).header("WWW-Authenticate", containsString("invalid_dpop_proof"))
    }

    @Test
    fun `a replayed proof is refused`() {
        CustomerTokenSource.claims = customerClaims()
        val proof = DpopTestProofs.proof(key)
        post(LIST, proof = proof).statusCode(200)
        post(LIST, proof = proof).statusCode(401).header("WWW-Authenticate", containsString("invalid_dpop_proof"))
    }

    @Test
    fun `a proof bound to another URI is refused`() {
        CustomerTokenSource.claims = customerClaims()
        post(LIST, proof = DpopTestProofs.proof(key, htu = "https://other.example/mcp")).statusCode(401)
    }

    @Test
    fun `an unknown client is refused and the attempt is audited`() {
        // Its own subject: refusal audits share one window per subject (see the flood test).
        CustomerTokenSource.claims =
            customerClaims(azp = "mcp-not-declared", sub = "unknown-client-0000-0000-000000000004")
        post(CALL).statusCode(401).header("WWW-Authenticate", containsString("invalid_token"))
        assertThat(recorder.events.single().result).isEqualTo(AuditResult.DENIED)
    }

    @Test
    fun `a declared but disabled client is refused`() {
        CustomerTokenSource.claims = customerClaims(azp = "mcp-disabled-test")
        post(LIST).statusCode(401)
    }

    private companion object {
        const val CUSTOMER = "c0ffee00-0000-0000-0000-000000000001"
        const val BURST_LIMIT = 50
        const val CONSENT = "11111111-1111-1111-1111-111111111111"
        const val LIST = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
        val CALL = """{"jsonrpc":"2.0","id":1,"method":"tools/call",""" +
            """"params":{"name":"${TestPolicyDecisionPoint.ALLOWED_TOOL}","arguments":{}}}"""
    }

    @Test
    fun `a NUL in the JSON-RPC id is refused before the customer branch and never echoed`() {
        CustomerTokenSource.claims = customerClaims()
        val body = post("""{"jsonrpc":"2.0","id":"a\u0000b","method":"tools/list","params":{}}""")
            .statusCode(400)
            .extract().asString()
        assertThat(body).doesNotContain("\\u0000").doesNotContain("\u0000")
        assertThat(body).contains("\"id\":null")
    }

    @Test
    fun `an admitted customer is throttled per subject and client before the proof is checked`() {
        CustomerTokenSource.claims = customerClaims(sub = "throttle-subject-0000-0000-000000000002")
        val statuses = (1..20).map { post(LIST).extract().statusCode() }
        assertThat(statuses).contains(429)
        assertThat(statuses.first()).isEqualTo(200)
    }

    /** A shared limiter store that is down, as a refused or timed-out Valkey would be. */
    private object DownStore : com.openbank.mcp.infrastructure.ratelimit.SharedRateLimitWindows {
        private fun down(): Nothing =
            throw com.openbank.mcp.infrastructure.ratelimit.RateLimitStoreUnavailableException("down")

        override fun hit(key: String, windowSeconds: Long): Long = down()

        override fun acquire(key: String, token: String, max: Int, leaseMs: Long): Boolean = down()

        override fun renewAll(held: List<Pair<String, String>>, leaseMs: Long) = down()

        override fun release(key: String, token: String) = down()
    }

    @Test
    fun `a caller over budget on the customer path is metered as throttled - exactly once per refusal`() {
        // Positive control for the store-down test below: the same counter MUST move for a real refusal.
        CustomerTokenSource.claims = customerClaims(sub = "metered-burst-0000-0000-000000000005")
        val throttled = { meters.find("openbank.mcp.throttled").tag("surface", "tools_call").counter()?.count() ?: 0.0 }
        val before = throttled()
        var status = 200
        var calls = 0
        while (status != 429 && calls < BURST_LIMIT) {
            status = post(LIST).extract().statusCode()
            calls++
        }
        assertThat(status).`as`("the burst reaches a refusal").isEqualTo(429)
        assertThat(throttled() - before).`as`("one refusal, one throttled count").isEqualTo(1.0)
    }

    @Test
    fun `a limiter-store failure on the customer path is a 503 with Retry-After, not a throttled caller`() {
        CustomerTokenSource.claims = customerClaims(sub = "store-down-0000-0000-0000-000000000004")
        val throttled = { meters.find("openbank.mcp.throttled").tag("surface", "tools_call").counter()?.count() ?: 0.0 }
        val before = throttled()
        limiter.shared = DownStore
        try {
            repeat(3) {
                // Not 429: a client must not read a store outage as "you are over budget".
                post(LIST).statusCode(503).header("Retry-After", "5")
            }
        } finally {
            limiter.shared = null
        }
        assertThat(throttled()).`as`("a store outage is not callers over budget").isEqualTo(before)
    }

    @Test
    fun `a flood of refused calls writes at most one audit row per subject per window`() {
        CustomerTokenSource.claims =
            customerClaims(azp = "mcp-not-declared", sub = "flood-subject-0000-0000-000000000003")
        repeat(10) { post(CALL).statusCode(401) }
        // One per minute window; two only if the run straddles a minute boundary.
        assertThat(recorder.events.size).isBetween(1, 2)
    }
}
