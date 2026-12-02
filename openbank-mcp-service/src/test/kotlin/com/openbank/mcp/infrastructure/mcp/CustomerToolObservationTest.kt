// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.mcp

import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.mcp.application.McpCallAuditor.Decision
import com.openbank.mcp.infrastructure.customer.CustomerReadTools
import com.openbank.mcp.infrastructure.observability.McpMetricsAdapter
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CustomerToolObservationTest {
    @Test
    fun `real and synthetic reads retain their separate outcomes and latency series`() {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val deps = CustomerChannelDeps().apply {
            metrics = McpMetricsAdapter(registry)
            tools = mockk<CustomerReadTools> { every { capabilityOf("get_balance") } returns "read_balances" }
            taint = SyntheticTaintContext()
        }
        deps.recordToolCall("get_balance", Decision.ALLOW, "test", System.nanoTime())
        deps.taint.tainted = true
        deps.recordToolCall("get_balance", Decision.UNAVAILABLE, "test", System.nanoTime())
        deps.recordToolCall("get_balance", Decision.DENY, "test", System.nanoTime())

        fun calls(synthetic: String, decision: Decision, result: String) = registry.get("openbank.mcp.tool_calls")
            .tags("tool", "get_balance", "channel", "customer", "synthetic", synthetic)
            .tags("decision", decision.name, "result", result)
            .counter().count()
        fun timings(synthetic: String) = registry.get("openbank.mcp.tool_call.duration")
            .tag("synthetic", synthetic).timer().count()

        assertThat(calls("false", Decision.ALLOW, "SUCCESS")).isEqualTo(1.0)
        assertThat(calls("false", Decision.UNAVAILABLE, "FAILURE")).isZero()
        assertThat(calls("true", Decision.UNAVAILABLE, "FAILURE")).isEqualTo(1.0)
        assertThat(calls("true", Decision.DENY, "DENIED")).isEqualTo(1.0)
        assertThat(timings("true")).isEqualTo(2)
        assertThat(timings("false")).isEqualTo(1)
    }
}
