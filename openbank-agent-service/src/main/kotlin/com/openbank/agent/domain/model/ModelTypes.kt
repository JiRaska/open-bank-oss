// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.domain.model

import com.fasterxml.jackson.databind.JsonNode

/**
 * Provider-agnostic chat/completion contract (ADR-0031 D6, "model-agnostic via a gateway").
 *
 * Nothing here is specific to Anthropic, OpenAI, vLLM or any vendor: a [ModelProvider] adapter
 * translates these neutral types to and from a concrete wire format. Adding a new model is a
 * config entry; adding a new *kind* of backend is one adapter implementing [ModelProvider].
 */

enum class ChatRole { SYSTEM, USER, ASSISTANT, TOOL }

/**
 * One turn in the conversation. [toolCalls] is set on an ASSISTANT turn that asks to invoke
 * tools; [toolCallId] ties a TOOL turn back to the invocation it answers.
 */
data class ChatMessage(
    val role: ChatRole,
    val content: String = "",
    val toolCalls: List<ToolInvocation> = emptyList(),
    val toolCallId: String? = null,
)

/** A tool the model is allowed to call this turn — neutral mirror of an MCP tool definition. */
data class ToolSpec(val name: String, val description: String, val inputSchema: Map<String, Any>)

/** The model's request to run a tool. [arguments] is whatever JSON the model produced. */
data class ToolInvocation(val id: String, val name: String, val arguments: JsonNode)

enum class StopReason { END, TOOL_USE, MAX_TOKENS, FILTERED, ERROR }

/**
 * Token counts of one completion. Null means the provider reported no `usage` at all — a different
 * fact from a reported zero, so it must stay distinguishable (same rule as the shared adapters'
 * `LlmCallMetricsPort.TOKENS_UNKNOWN`; #20379).
 */
data class ModelUsage(val inputTokens: Int? = null, val outputTokens: Int? = null)

/** A neutral completion request. [model] is the registry id, not a provider-specific name. */
data class ModelRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val tools: List<ToolSpec> = emptyList(),
    val maxTokens: Int = 1024,
    val temperature: Double = 0.0,
    /**
     * The charter id of the agent this completion is for. Sent as the OpenAI `user` field so the
     * LiteLLM gateway's `langfuse_otel` span carries `user.id`, which Langfuse records as the
     * observation's userId — the per-agent dimension of the AI-cost exporter. Null leaves the
     * field off. Set by [com.openbank.agent.application.ModelGateway], not by callers.
     */
    val endUserId: String? = null,
)

data class ModelResponse(
    val content: String = "",
    val toolInvocations: List<ToolInvocation> = emptyList(),
    val stopReason: StopReason = StopReason.END,
    val usage: ModelUsage = ModelUsage(),
    val modelId: String,
    val modelVersion: String = "unknown",
)

enum class Sensitivity { HOSTED, SELF_HOSTED }

/**
 * A registered model, assembled from config (`model-gateway.models[*]`). The gateway resolves a
 * request's `model` id to one of these, then dispatches to the [ModelProvider] whose key equals
 * [provider]. [sensitivity] drives routing — PII / money-path context must pin to SELF_HOSTED
 * (ADR-0031 D6); HOSTED is for general reasoning.
 */
data class ModelDescriptor(
    val id: String,
    val provider: String,
    val endpoint: String? = null,
    val sensitivity: Sensitivity = Sensitivity.HOSTED,
    val enabled: Boolean = true,
)
