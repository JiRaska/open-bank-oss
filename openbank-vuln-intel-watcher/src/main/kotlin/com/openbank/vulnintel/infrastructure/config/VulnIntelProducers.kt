// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.config

import com.openbank.libs.llm.LlmGatewayPort
import com.openbank.libs.llm.OpenAiCompatibleLlmGatewayClient
import com.openbank.libs.observability.LlmCallMetrics
import com.openbank.vulnintel.application.VulnIntelLimits
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.application.port.DraftTicketPolicyPort
import com.openbank.vulnintel.application.port.InventoryPort
import com.openbank.vulnintel.application.port.TriageIssuePort
import com.openbank.vulnintel.application.port.TriageNotePort
import com.openbank.vulnintel.application.port.VulnIntelStatePort
import com.openbank.vulnintel.application.port.WebFetchPort
import com.openbank.vulnintel.infrastructure.github.GitHubIssueAdapter
import com.openbank.vulnintel.infrastructure.inventory.PrometheusInventoryAdapter
import com.openbank.vulnintel.infrastructure.llm.LlmTriageNoteWriter
import com.openbank.vulnintel.infrastructure.policy.OpaDraftTicketPolicy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton

/** Wires the framework-free [VulnIntelRunService] to its adapters. Ports are produced as PORT types so tests replace them. */
@ApplicationScoped
class VulnIntelProducers {
    @Produces
    @ApplicationScoped
    fun inventory(config: VulnIntelConfig): InventoryPort = PrometheusInventoryAdapter(config)

    @Produces
    @ApplicationScoped
    fun llmGateway(config: VulnIntelConfig, metrics: LlmCallMetrics): LlmGatewayPort = OpenAiCompatibleLlmGatewayClient(
        baseUrl = config.model().gatewayUrl(),
        model = config.model().id(),
        apiKey = config.model().apiKey().orElse(""),
        metrics = metrics,
    )

    @Produces
    @ApplicationScoped
    fun notes(config: VulnIntelConfig, gateway: LlmGatewayPort): TriageNotePort = LlmTriageNoteWriter(
        gateway = gateway,
        modelId = config.model().id(),
        systemPrompt = loadPrompt(),
        maxContentChars = config.model().maxContentChars(),
    )

    @Produces
    @ApplicationScoped
    fun issues(config: VulnIntelConfig): TriageIssuePort = GitHubIssueAdapter(config)

    @Produces
    @ApplicationScoped
    fun draftTicketPolicy(config: VulnIntelConfig): DraftTicketPolicyPort = OpaDraftTicketPolicy(config)

    @Produces
    @Singleton
    @Suppress("LongParameterList")
    fun runService(
        config: VulnIntelConfig,
        inventory: InventoryPort,
        web: WebFetchPort,
        notes: TriageNotePort,
        issues: TriageIssuePort,
        policy: DraftTicketPolicyPort,
        state: VulnIntelStatePort,
    ): VulnIntelRunService = VulnIntelRunService(
        inventory,
        web,
        notes,
        issues,
        policy,
        state,
        VulnIntelLimits(
            tokensPerRun = config.tokensPerRun(),
            runsPerDay = config.runsPerDay(),
            maxIssuesPerRun = config.maxIssuesPerRun(),
            maxLookupsPerRun = config.maxLookupsPerRun(),
            lookback = config.lookback(),
            createIssues = config.createIssues(),
        ),
        config.osvBaseUrl(),
    ).also { it.killed = !config.enabled() }

    private fun loadPrompt(): String {
        val path = "/governance-prompts/vuln-intel-watcher/system.v1.md"
        return VulnIntelProducers::class.java.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }
            ?: error("prompt registry resource missing: $path — packaged by build.gradle.kts (ADR-0148)")
    }
}
