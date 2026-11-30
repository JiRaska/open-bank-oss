// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.PaymentProposalFunnel
import com.openbank.delegation.application.port.out.PaymentProposalFunnel.Stage
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.libs.observability.standardPercentiles
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration
import java.util.Optional

@ApplicationScoped
class McpMetricClients(
    @ConfigProperty(name = "openbank.delegation.mcp-metric-clients") configured: Optional<List<String>>,
) {
    val registered = configured.orElse(emptyList()).toSet()

    init {
        require(registered.size <= MAX_CLIENTS && registered.all { SHORT_ID.matches(it) && it != UNLISTED }) {
            "MCP metrics allow at most 25 registered short client IDs and reserve the unlisted bucket"
        }
    }

    fun label(client: String): String = if (client in registered) client else UNLISTED

    companion object {
        const val UNLISTED = "unlisted"
        private const val MAX_CLIENTS = 25
        private val SHORT_ID = Regex("[a-z0-9-]{1,32}")
    }
}

@Startup
@ApplicationScoped
class McpProposalMetrics(private val registry: MeterRegistry, private val clients: McpMetricClients) :
    PaymentProposalFunnel {
    init {
        Stage.entries.forEach { unclassified(it) }
        // Seed both decision series: Prometheus needs the zero before the first increment.
        for (client in clients.registered + McpMetricClients.UNLISTED) {
            for (synthetic in listOf(false, true)) {
                Stage.entries.forEach { counter(it, client, synthetic) }
            }
        }
    }

    override fun record(stage: Stage, proposal: PaymentProposal) {
        val origin = proposal.synthetic
        if (origin == null) {
            unclassified(stage).increment()
        } else {
            counter(stage, clients.label(proposal.mcpClientId), origin).increment()
        }
        if (stage == Stage.APPROVED || stage == Stage.REJECTED) {
            val duration = Duration.between(proposal.createdAt, requireNotNull(proposal.decidedAt))
            Timer.builder("openbank.mcp.customer.proposal.decision")
                .tag("outcome", stage.name.lowercase())
                .standardPercentiles().register(registry).record(duration)
        }
    }

    private fun unclassified(stage: Stage) = registry.counter(
        "openbank.mcp.customer.proposals.unclassified",
        "stage",
        stage.name.lowercase(),
    )

    private fun counter(stage: Stage, client: String, synthetic: Boolean) = registry.counter(
        "openbank.mcp.customer.proposals",
        "stage",
        stage.name.lowercase(),
        "client",
        client,
        "synthetic",
        synthetic.toString(),
    )
}
