// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.oauth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.mcp.application.McpInputBounds
import com.openbank.mcp.infrastructure.customer.CustomerReadTools.Companion.GET_PAYMENT_PROPOSAL_STATUS
import com.openbank.mcp.infrastructure.customer.CustomerReadTools.Companion.PROPOSE_PAYMENT
import com.openbank.mcp.infrastructure.customer.proposeSchema
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Scope
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import jakarta.ws.rs.core.Response.Status
import jakarta.ws.rs.core.Response.Status.FORBIDDEN
import jakarta.ws.rs.core.Response.Status.UNAUTHORIZED
import org.jboss.logging.Logger

internal fun interface HostedBankDpopBinding {
    fun thumbprint(vendor: Vendor): String?
}

/** Forwards only through the existing customer MCP DPoP authorization and mTLS boundaries. */
internal fun interface HostedBankMcpUpstream {
    suspend fun dispatch(vendor: Vendor, bankAccessToken: String, request: JsonNode, protocolVersion: String?): Reply

    class Reply(val status: Int, val body: JsonNode?)
}

/** Scope attenuation in both directions, before a tool can reach the bank's customer channel. */
internal class HostedMcpDispatch(
    private val mapper: ObjectMapper,
    private val grants: HostedVendorGrants,
    private val bankAccess: HostedBankAccess,
    private val upstream: HostedBankMcpUpstream,
    private val proposalsEnabled: Boolean = false,
) {
    sealed interface Outcome {
        class Forwarded(val reply: HostedBankMcpUpstream.Reply) : Outcome
        class Unsupported(val id: JsonNode) : Outcome
        class ProposalScopeRequired(val id: JsonNode) : Outcome
        data object NotificationAccepted : Outcome

        enum class Refused : Outcome {
            INVALID_TOKEN,
            INVALID_REQUEST,
            OUTSIDE_SCOPE,
            INSUFFICIENT_SCOPE,
            BANK_UNAVAILABLE,
        }
    }

    suspend fun dispatch(accessToken: String, request: JsonNode, protocolVersion: String? = null): Outcome {
        if (protocolVersion != null &&
            !PROTOCOL_VERSION.matches(protocolVersion)
        ) {
            return Outcome.Refused.INVALID_REQUEST
        }
        val identity = grants.admit(accessToken) ?: return Outcome.Refused.INVALID_TOKEN
        if (request !is ObjectNode || request.path("jsonrpc").textValue() != "2.0") {
            return Outcome.Refused.INVALID_REQUEST
        }
        val method = request.path("method").textValue() ?: return Outcome.Refused.INVALID_REQUEST
        if (method.startsWith("notifications/") && request.has("id")) return Outcome.Refused.INVALID_REQUEST
        val proposalsPermitted = proposalsEnabled && identity.scope == Scope.BALANCE_AND_PROPOSAL
        if (!allowed(method, request, proposalsPermitted)) return refuseMethod(method, request, identity.vendor)
        val bankRequest = bankToolRequest(identity.vendor, method, request)
            ?: return Outcome.Refused.INVALID_REQUEST
        val bank = bankAccess.load(identity.vendor, identity.connectionId)
            ?: return Outcome.Refused.INVALID_TOKEN
        val response = upstream.dispatch(identity.vendor, bank.access, bankRequest, protocolVersion)
        return projectReply(method, response, proposalsPermitted, identity.vendor)
    }

    private fun projectReply(
        method: String,
        response: HostedBankMcpUpstream.Reply,
        proposalsPermitted: Boolean,
        vendor: Vendor,
    ): Outcome {
        if (response.status == UNAUTHORIZED.statusCode || response.status == FORBIDDEN.statusCode) {
            return Outcome.Refused.INVALID_TOKEN
        }
        if (Status.Family.familyOf(response.status) != Status.Family.SUCCESSFUL) return Outcome.Refused.BANK_UNAVAILABLE
        return when (method) {
            "initialize" -> hostedCapabilities(response)
            "notifications/initialized" -> Outcome.NotificationAccepted
            "tools/list" -> filtered(response, proposalsPermitted, vendor)
            else -> Outcome.Forwarded(response)
        }
    }

    private companion object {
        val PROTOCOL_VERSION = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        val log = Logger.getLogger(HostedMcpDispatch::class.java)
    }

    private fun allowed(method: String, request: JsonNode, proposalsPermitted: Boolean): Boolean = when (method) {
        "initialize", "notifications/initialized", "ping", "tools/list" -> true
        "tools/call" -> request.path("params").path("name").textValue()?.let {
            toolAllowed(it, proposalsPermitted)
        } == true
        else -> false
    }

    private fun toolAllowed(name: String, proposalsPermitted: Boolean): Boolean = when (name) {
        PROPOSE_PAYMENT, GET_PAYMENT_PROPOSAL_STATUS -> proposalsPermitted
        else -> HostedVendorGrants.allowsTool(name)
    }

    private fun refuseMethod(method: String, request: JsonNode, vendor: Vendor): Outcome {
        if (method == "tools/call") {
            if (proposalsEnabled && request.path("params").path("name").textValue() == PROPOSE_PAYMENT) {
                if (vendor != Vendor.CHATGPT) return Outcome.Refused.INSUFFICIENT_SCOPE
                return proposalScopeRequired(request)
            }
            log.info("Hosted MCP refused category=TOOL_OUTSIDE_SCOPE")
            return Outcome.Refused.OUTSIDE_SCOPE
        }
        val category = when (method) {
            "resources/list", "resources/templates/list", "resources/read" -> "RESOURCE_RPC"
            "prompts/list", "prompts/get" -> "PROMPT_RPC"
            else -> "OTHER_RPC"
        }
        log.infof("Hosted MCP refused category=%s", category)
        if (McpInputBounds.containsNul(request) || request.get("params")?.isContainerNode == false) {
            return Outcome.Refused.INVALID_REQUEST
        }
        val id = request.get("id") ?: return Outcome.NotificationAccepted
        if (!id.isTextual && !id.isIntegralNumber) {
            return Outcome.Refused.INVALID_REQUEST
        }
        return Outcome.Unsupported(id)
    }

    private fun hostedCapabilities(reply: HostedBankMcpUpstream.Reply): Outcome {
        val body = (reply.body as? ObjectNode)?.deepCopy() ?: return Outcome.Refused.BANK_UNAVAILABLE
        if (body.has("error")) return Outcome.Forwarded(reply)
        val capabilities = body.path("result").path("capabilities") as? ObjectNode
            ?: return Outcome.Refused.BANK_UNAVAILABLE
        capabilities.retain("tools")
        return Outcome.Forwarded(HostedBankMcpUpstream.Reply(reply.status, body))
    }

    private fun filtered(reply: HostedBankMcpUpstream.Reply, proposalsPermitted: Boolean, vendor: Vendor): Outcome {
        val body = (reply.body as? ObjectNode)?.deepCopy() ?: return Outcome.Refused.BANK_UNAVAILABLE
        if (body.has("error")) return Outcome.Forwarded(reply)
        val result = body.path("result") as? ObjectNode ?: return Outcome.Refused.BANK_UNAVAILABLE
        val list = result.path("tools").takeIf(JsonNode::isArray) ?: return Outcome.Refused.BANK_UNAVAILABLE
        val allowed = result.arrayNode()
        list.filter {
            val name = it.path("name").textValue()
            name != null && name != PROPOSE_PAYMENT && toolAllowed(name, proposalsPermitted)
        }.forEach { allowed.add(annotateReadOnlyStatus(it)) }
        val canRequestProposalConsent = proposalsEnabled && vendor == Vendor.CHATGPT && !proposalsPermitted
        val canUseProposalTool = proposalsPermitted && list.any { it.path("name").textValue() == PROPOSE_PAYMENT }
        if (canRequestProposalConsent || canUseProposalTool) {
            allowed.add(proposalDescriptor())
        }
        result.set<JsonNode>("tools", allowed)
        return Outcome.Forwarded(HostedBankMcpUpstream.Reply(reply.status, body))
    }

    private fun proposalDescriptor(): ObjectNode {
        val descriptor = mapper.createObjectNode()
        descriptor.put("name", PROPOSE_PAYMENT)
        descriptor.put(
            "description",
            "Record a draft for review and approval in the OpenBank app. " +
                "The tool cannot execute a payment. Reuse the same clientRequestId when retrying.",
        )
        descriptor.putObject("annotations").put("readOnlyHint", false).put("destructiveHint", false)
        descriptor.set<JsonNode>("inputSchema", mapper.valueToTree(proposeSchema()))
        val schemes = descriptor.putArray("securitySchemes")
        val oauth = schemes.addObject().put("type", "oauth2")
        val scopes = oauth.putArray("scopes")
        Scope.BALANCE_AND_PROPOSAL.wire.split(" ").forEach(scopes::add)
        descriptor.putObject("_meta").set<JsonNode>("securitySchemes", schemes.deepCopy())
        return descriptor
    }
}

private fun annotateReadOnlyStatus(descriptor: JsonNode): JsonNode {
    if (descriptor is ObjectNode && descriptor.path("name").textValue() == GET_PAYMENT_PROPOSAL_STATUS) {
        val annotations = descriptor.path("annotations") as? ObjectNode ?: descriptor.putObject("annotations")
        annotations.put("readOnlyHint", true)
    }
    return descriptor
}

private fun proposalScopeRequired(request: JsonNode): HostedMcpDispatch.Outcome {
    val id = request.get("id")?.takeIf { it.isTextual || it.isIntegralNumber }
        ?: return HostedMcpDispatch.Outcome.Refused.INVALID_REQUEST
    if (McpInputBounds.containsNul(request)) return HostedMcpDispatch.Outcome.Refused.INVALID_REQUEST
    return HostedMcpDispatch.Outcome.ProposalScopeRequired(id)
}

private const val CHATGPT_LINK_ID = "link_id"
private const val MAX_CHATGPT_LINK_ID_LENGTH = 256

/** ChatGPT's selection of its own connector is independent of the bank grant in the access token. */
private fun bankToolRequest(vendor: Vendor, method: String, request: ObjectNode): ObjectNode? {
    if (vendor != Vendor.CHATGPT || method != "tools/call") return request
    val params = request.path("params")
    when (params.path("name").textValue()) {
        PROPOSE_PAYMENT, GET_PAYMENT_PROPOSAL_STATUS -> Unit
        else -> return request
    }
    val arguments = params.path("arguments")
    val routingValue = arguments.get(CHATGPT_LINK_ID) ?: return request
    val linkId = routingValue.textValue() ?: return null
    if (linkId.isBlank() || linkId.length > MAX_CHATGPT_LINK_ID_LENGTH || McpInputBounds.containsNul(routingValue)) {
        return null
    }
    val bankRequest = request.deepCopy()
    (bankRequest.path("params").path("arguments") as ObjectNode).remove(CHATGPT_LINK_ID)
    return bankRequest
}
