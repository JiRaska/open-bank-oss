// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.PaymentProposalFunnel.Stage
import com.openbank.delegation.domain.model.PaymentProposal
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.Optional

class McpProposalMetricsTest {
    @Test
    fun `unknown client IDs share a seeded bucket and only customer decisions measure duration`() {
        val registry = SimpleMeterRegistry()
        val metrics = McpProposalMetrics(registry, McpMetricClients(Optional.of(listOf("registered"))))
        val created = OffsetDateTime.parse("2026-01-01T10:00:00Z")
        val draft = mockk<PaymentProposal>()
        every { draft.mcpClientId } returns "private/unregistered"
        every { draft.synthetic } returns true
        every { draft.createdAt } returns created
        every { draft.decidedAt } returns created.plusMinutes(2)
        val counter = registry.get("openbank.mcp.customer.proposals")
            .tags("stage", "refused_limit", "client", "unlisted", "synthetic", "true").counter()
        assertThat(counter.count()).isZero()
        metrics.record(Stage.REFUSED_LIMIT, draft)
        assertThat(counter.count()).isEqualTo(1.0)
        every { draft.synthetic } returns null
        metrics.record(Stage.REFUSED_LIMIT, draft)
        val unknown = registry.get("openbank.mcp.customer.proposals.unclassified")
            .tag("stage", "refused_limit").counter()
        assertThat(unknown.count()).isEqualTo(1.0)
        assertThat(counter.count()).isEqualTo(1.0)
        assertThat(registry.find("openbank.mcp.customer.proposal.decision").timers()).isEmpty()
        metrics.record(Stage.REJECTED, draft)
        val timer = registry.get("openbank.mcp.customer.proposal.decision").tag("outcome", "rejected").timer()
        assertThat(timer.count()).isEqualTo(1L)
        assertThat(timer.totalTime(java.util.concurrent.TimeUnit.MINUTES)).isEqualTo(2.0)
        assertThat(registry.meters.mapNotNull { it.id.getTag("client") }.distinct()).containsExactlyInAnyOrder(
            "registered",
            "unlisted",
        )
    }
}
