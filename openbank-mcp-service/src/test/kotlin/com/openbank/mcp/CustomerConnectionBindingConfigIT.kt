// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.customer.CustomerChannel
import com.openbank.mcp.infrastructure.customer.CustomerChannelAdmission
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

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
