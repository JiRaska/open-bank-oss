// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.audit

import com.openbank.libs.audit.AuditChainOutbox
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.HashLinkedOutboxAuditEventPublisher
import com.openbank.mcp.application.McpAccountRefs
import com.openbank.mcp.application.McpCallAuditor
import com.openbank.mcp.application.McpToolRegistry
import com.openbank.mcp.application.port.out.McpMetricsPort
import com.openbank.mcp.infrastructure.customer.CustomerReadTools
import io.quarkus.arc.properties.IfBuildProperty
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative

/** Project the event before it is hashed. Only bank-defined values can enter the durable payload. */
@ApplicationScoped
@Alternative
@Priority(McpDurableAuditPublisher.PRIORITY)
@IfBuildProperty(
    name = HashLinkedOutboxAuditEventPublisher.SELECTOR,
    stringValue = HashLinkedOutboxAuditEventPublisher.MODE,
)
class McpDurableAuditPublisher(
    outbox: AuditChainOutbox,
    private val refs: McpAccountRefs,
    private val agentTools: McpToolRegistry,
    private val customerTools: CustomerReadTools,
) : AuditEventPublisher {
    // The audit source is the fleet's canonical service identity; application names include a deployment prefix.
    private val sourceService = "mcp-service"
    private val chain = HashLinkedOutboxAuditEventPublisher(outbox, sourceService)

    override suspend fun publish(event: AuditEvent) {
        val name = event.resourceId.orEmpty()
        val capability = customerTools.capabilityOf(name) ?: agentTools.capabilities[name]
        val resource = when {
            event.operation == "mcp.tools.list" -> "tools/list"
            capability != null -> name
            else -> McpMetricsPort.UNMAPPED_TOOL
        }
        val details = buildMap {
            if (capability != null) put("capability", capability)
            McpCallAuditor.Decision.entries.firstOrNull { it.name == event.payload["policy_decision"] }?.let {
                put("policy_decision", it.name)
            }
            (event.payload["consent_id"] as? String)?.takeUnless { it == "none" }?.let {
                put("consent_ref", refs.auditRef("consent", it))
            }
            for (counter in listOf("tools_returned", "tools_total", "pdp_errors")) {
                (event.payload[counter] as? Int)?.let { put(counter, it) }
            }
        }
        chain.publish(
            event.copy(
                actorId = if (event.actorId == "unknown") "unknown" else refs.auditRef("actor", event.actorId),
                resourceId = resource,
                actChain = event.actChain.map { refs.auditRef("actor", it) },
                sessionId = event.sessionId?.let { refs.auditRef("session", it) },
                ipAddress = null,
                userAgent = null,
                traceId = null,
                payload = details,
            ),
        )
    }

    companion object {
        const val PRIORITY = HashLinkedOutboxAuditEventPublisher.PRIORITY + 1
    }
}
