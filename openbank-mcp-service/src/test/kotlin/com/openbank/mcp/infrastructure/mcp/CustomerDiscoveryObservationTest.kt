// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.mcp

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.mcp.TestHttpRequests
import com.openbank.mcp.TestJsonWebToken
import com.openbank.mcp.application.port.out.ConsentContext
import com.openbank.mcp.application.protocol.McpResponse
import com.openbank.mcp.application.protocol.ToolDefinition
import com.openbank.mcp.application.protocol.ToolsListResult
import com.openbank.mcp.infrastructure.customer.CustomerChannelAdmission
import com.openbank.mcp.infrastructure.customer.CustomerGrant
import com.openbank.mcp.infrastructure.customer.GrantLookupUnavailable
import com.openbank.mcp.infrastructure.customer.McpClientAllowlist
import com.openbank.mcp.infrastructure.observability.McpCustomerClientAllowlist
import com.openbank.mcp.infrastructure.observability.McpMetricsAdapter
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CustomerDiscoveryObservationTest {
    private val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val mapper = jacksonObjectMapper()
    private val jwt = TestJsonWebToken(
        mapOf("sub" to "test-customer", "party_id" to "00000000-0000-0000-0000-000000000001", "azp" to "unverified"),
    )
    private val admission = mockk<CustomerChannelAdmission> {
        every { isCustomerToken(jwt) } returns true
    }
    private val grant = mockk<CustomerGrant>()
    private val tool = mockk<ToolDefinition>()
    private val deps = CustomerChannelDeps().apply {
        metrics = McpMetricsAdapter(registry, McpCustomerClientAllowlist(listOf("registered", "unverified")))
        channel = mockk {
            every { admission } returns this@CustomerDiscoveryObservationTest.admission
            every { sharedThrottles } returns null
        }
        grantCache = mockk()
        limiter = mockk(relaxed = true)
        auditor = mockk(relaxed = true)
        tools = mockk {
            every { totalTools } returns 1
            every { list(eq(listOf(grant)), eq(false), any()) } returns listOf(tool)
            every { list(eq(emptyList()), eq(false), any()) } returns emptyList()
        }
        taint = SyntheticTaintContext()
    }
    private val endpoint = McpEndpoint(
        mockk(),
        mockk(),
        mockk(),
        mockk { every { token } returns jwt },
        mapper,
        "mcp",
        "1",
        "test",
    ).apply {
        customerDeps = deps
        metrics = deps.metrics
        httpRequest = TestHttpRequests.withHeaders()
    }
    private val request = mapper.readTree("""{"id":1,"method":"tools/list"}""")

    private fun counter(meter: String, client: String, synthetic: Boolean, vararg labels: String): Double =
        registry.get("openbank.mcp.$meter")
            .tags("channel", "customer", "client", client, "synthetic", synthetic.toString())
            .tags(*labels).counter().count()

    @Test
    fun `admitted discovery separates success denial and unavailable grants per trusted traffic class`() {
        val admitted = CustomerChannelAdmission.Outcome.Admitted(
            ConsentContext("test", "test", emptyList()),
            McpClientAllowlist.Client("registered", McpClientAllowlist.Tier.H, true),
            null,
        )
        coEvery { admission.admit(jwt, null, emptyList(), any()) } returns admitted
        every { deps.grantCache.grants(any(), false) } returns listOf(grant)
        fun displayed() = ((endpoint.handleCustomer(request).entity as McpResponse).result as ToolsListResult).tools

        assertThat(displayed()).containsExactly(tool)
        deps.taint.tainted = true
        every { deps.grantCache.grants(any(), false) } returns emptyList()
        assertThat(displayed()).isEmpty()
        every { deps.grantCache.grants(any(), false) } throws GrantLookupUnavailable("test dependency unavailable")
        assertThat(displayed()).isEmpty()

        verify(exactly = 3) { deps.grantCache.grants(any(), false) }
        assertThat(counter("requests", "registered", false, "method", "tools/list")).isEqualTo(1.0)
        assertThat(counter("requests", "registered", true, "method", "tools/list")).isEqualTo(2.0)
        assertThat(counter("caller_identity", "registered", false, "source", "token")).isEqualTo(1.0)
        assertThat(counter("caller_identity", "registered", true, "source", "token")).isEqualTo(2.0)
        assertThat(counter("tools_list", "registered", false, "outcome", "ok")).isEqualTo(1.0)
        assertThat(counter("tools_list", "registered", true, "outcome", "grant_denied")).isEqualTo(1.0)
        assertThat(counter("tools_list", "registered", true, "outcome", "grant_unavailable")).isEqualTo(1.0)
        assertThat(registry.scrape()).doesNotContain("unverified")
    }

    @Test
    fun `a refusal records the matched customer route without attributing the unverified client`() {
        coEvery { admission.admit(jwt, null, emptyList(), any()) } returns
            CustomerChannelAdmission.Outcome.Refused(401, null, "test unadmitted credential")
        assertThat(endpoint.handleCustomer(request).status).isEqualTo(401)

        assertThat(counter("requests", "unlisted", false, "method", "tools/list")).isEqualTo(1.0)
        assertThat(counter("caller_identity", "unlisted", false, "source", "resolution_failed")).isEqualTo(1.0)
        assertThat(counter("tools_list", "unlisted", false, "outcome", "anonymous_denied")).isEqualTo(1.0)
        assertThat(registry.scrape()).doesNotContain("unverified", "registered")
        verify(exactly = 0) { deps.grantCache.grants(any(), any()) }
    }
}
