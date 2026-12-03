// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.customer.CustomerChannel
import com.openbank.mcp.infrastructure.customer.CustomerChannelAdmission
import com.openbank.mcp.infrastructure.customer.DpopTestProofs
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.http.ContentType
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import javax.net.ssl.SSLException

/**
 * `mcp.customer.connection-binding.enabled` must reach [CustomerChannel] THROUGH Quarkus config: the
 * only other test (CustomerChannelAdmissionTest) builds the class by hand, so a refactor that moved
 * the property onto a non-@Inject constructor — leaving the default `false` in force — would pass it.
 * Both values are asserted by their observable admission outcome on the injected bean.
 */
private const val NO_CONNECTION = "token has no valid MCP connection"
private const val BINDING_UNAVAILABLE = "MCP connection binding is unavailable"

private object NoThrottles : CustomerChannelAdmission.Throttles {
    override suspend fun proofKey(thumbprint: String): String? = null
    override suspend fun client(clientId: String): String? = null
    override suspend fun subject(subject: String, clientId: String): String? = null
}

private fun customerToken(vararg extra: Pair<String, Any?>) = TestJsonWebToken(
    mapOf(
        "iss" to "https://kc.test.example/realms/openbank-customers",
        "sub" to "customer-binding-it",
        "aud" to "openbank-mcp-service",
        "azp" to "mcp-local-test",
        *extra,
    ),
)

private fun refusalReason(channel: CustomerChannel, vararg extra: Pair<String, Any?>): String? = runBlocking {
    val admission = checkNotNull(channel.admission) { "customer channel must be on in this profile" }
    val outcome = admission.admit(customerToken(*extra), null, emptyList(), NoThrottles)
    (outcome as? CustomerChannelAdmission.Outcome.Refused)?.reason
}

/** Literals only: a profile loads in a different classloader from the test class (CLAUDE.md). */
private fun customerOn(binding: String) = mapOf(
    "mcp.customer.enabled" to "true",
    "mcp.customer.shared-store" to "memory",
    "mcp.customer.issuer" to "https://kc.test.example/realms/openbank-customers",
    "mcp.customer.allowlist" to "classpath:test-mcp-client-allowlist.yaml",
    "mcp.customer.connection-binding.enabled" to binding,
)

@QuarkusTest
@TestProfile(CustomerConnectionBindingOnIT.BindingOn::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class CustomerConnectionBindingOnIT {
    class BindingOn : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = customerOn("true") + GatewayTls.listener()

        // ProxyForwardingGuard refuses to boot the customer root without mTLS client-auth=required.
        override fun testResources() = GatewayTls.resources
    }

    @Inject
    lateinit var channel: CustomerChannel

    @Test
    fun `binding on - a customer token with no bound connection is refused`() {
        assertThat(refusalReason(channel)).isEqualTo(NO_CONNECTION)
    }
}

@QuarkusTest
@TestProfile(CustomerConnectionBindingOffIT.BindingOff::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class CustomerConnectionBindingOffIT {
    class BindingOff : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = customerOn("false") + GatewayTls.listener()

        // ProxyForwardingGuard refuses to boot the customer root without mTLS client-auth=required.
        override fun testResources() = GatewayTls.resources
    }

    @Inject
    lateinit var channel: CustomerChannel

    @Test
    fun `binding off - an unbound token passes the binding gate and a bound one is refused`() {
        // Past the binding gate the next gate (DPoP) refuses for its own reason, never the binding one.
        assertThat(refusalReason(channel)).isNotEqualTo(NO_CONNECTION).isNotEqualTo(BINDING_UNAVAILABLE)
        assertThat(refusalReason(channel, "openbank_mcp_connection_id" to "00000000-0000-4000-8000-000000000001"))
            .isEqualTo(BINDING_UNAVAILABLE)
    }
}

/**
 * #18024 review: the binding gate over the REAL mTLS listener, not only `admission.admit`. With the
 * gateway's client certificate a customer token carrying no MCP connection is refused by the binding
 * gate itself (its reason is in the challenge); without a client certificate the handshake fails
 * before any MCP code runs.
 */
@QuarkusTest
@TestProfile(CustomerConnectionBindingHttpIT.BindingOnOverTls::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class CustomerConnectionBindingHttpIT {
    class BindingOnOverTls : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = customerOn("true") + GatewayTls.listener()

        override fun testResources() = GatewayTls.resources

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(CustomerTokenSource::class.java)
    }

    private val key = DpopTestProofs.newKey()

    @AfterEach
    fun reset() {
        CustomerTokenSource.claims = emptyMap()
    }

    private fun post(identity: String?) = GatewayTls.spec(identity).contentType(ContentType.JSON)
        .header("Host", "mcp.test.example")
        .header("Authorization", "DPoP ${DpopTestProofs.ACCESS_TOKEN}")
        .header("DPoP", DpopTestProofs.proof(key))
        .body(LIST_TOOLS).post("/customer/mcp")

    @Test
    fun `with the gateway certificate an unbound customer token is refused by the binding gate`() {
        CustomerTokenSource.claims = mapOf(
            "iss" to DpopTestProofs.ISSUER,
            "sub" to "c0ffee00-0000-0000-0000-000000000002",
            "aud" to "openbank-mcp-service",
            "azp" to "mcp-local-test",
            "cnf" to mapOf("jkt" to DpopTestProofs.jkt(key)),
        )

        post("gateway").then().statusCode(401)
            .header("WWW-Authenticate", containsString(NO_CONNECTION))
    }

    @Test
    fun `without a client certificate the customer root is not reachable at all`() {
        // A TLS handshake failure (client-auth=required, no certificate), not a generic socket error.
        assertThatThrownBy { post(null) }.isInstanceOf(SSLException::class.java)
    }

    private companion object {
        const val LIST_TOOLS = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
    }
}
