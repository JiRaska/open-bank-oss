// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.mcp

import com.openbank.libs.audit.AuditResult
import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.mcp.application.McpCallAuditor
import com.openbank.mcp.application.port.out.McpMetricsPort
import com.openbank.mcp.infrastructure.customer.CustomerChannel
import com.openbank.mcp.infrastructure.customer.CustomerGrantCache
import com.openbank.mcp.infrastructure.customer.CustomerReadTools
import com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter
import com.openbank.mcp.infrastructure.telemetry.McpToolCallFacts
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Duration
import java.util.UUID

/**
 * Everything the customer-channel branch of `/mcp` ([McpCustomerBranch]) collaborates with, held in
 * one bean so [McpEndpoint] injects a single field for the whole channel (ADR-0383 / ADR-0385).
 *
 * Why a holder: each customer-channel slice used to add one more collaborator, which meant one more
 * [McpCustomerBranch] constructor parameter AND one more `lateinit` plus wiring line in [McpEndpoint]
 * — the same three lines in every slice, so parallel slices conflicted with each other on every
 * rebase. A slice now adds one field-injected property here (each in its own block, appended in any
 * order) and reads it from [McpCustomerBranch]; neither the branch's constructor nor the endpoint's
 * wiring changes.
 *
 * Field injection, not a constructor, for exactly that reason: a new property is an independent
 * hunk, never an edit to a shared parameter list.
 */
@ApplicationScoped
class CustomerChannelDeps {
    /** The channel switch and, when on, its admission policy (`mcp.customer.enabled`). */
    @Inject
    lateinit var channel: CustomerChannel

    @Inject
    lateinit var auditor: McpCallAuditor

    @Inject
    lateinit var metrics: McpMetricsPort

    @Inject
    lateinit var limiter: McpRateLimiter

    @Inject
    lateinit var grantCache: CustomerGrantCache

    @Inject
    lateinit var tools: CustomerReadTools

    /** The subject-less audit key (#16847). */
    @Inject
    lateinit var clientAddress: ClientAddressResolver

    @Inject
    lateinit var taint: SyntheticTaintContext

    /** ADR-0384 D2 tool-call facts: one bounded telemetry row per customer `tools/call`. */
    @Inject
    lateinit var facts: McpToolCallFacts

    /** A call refused before any tool ran: [party] is null when the token carried none. */
    internal fun recordUnresolvedCall(
        tool: String,
        decision: McpCallAuditor.Decision,
        client: String,
        party: UUID?,
        startedAt: Long,
    ) {
        recordToolCall(tool, decision, client, startedAt)
        facts.recordUnresolved(
            client,
            registeredOrUnmapped(tool),
            decision == McpCallAuditor.Decision.UNAVAILABLE,
            party,
            startedAt,
            taint.tainted,
        )
    }

    /** A call the tool layer decided. The outcome's response text is reduced to a byte count there. */
    internal fun recordDecidedCall(
        tool: String,
        outcome: CustomerReadTools.Outcome,
        decision: McpCallAuditor.Decision,
        client: String,
        party: UUID,
        startedAt: Long,
    ) {
        recordToolCall(tool, decision, client, startedAt)
        facts.recordOutcome(client, registeredOrUnmapped(tool), party, outcome, startedAt, taint.tainted)
    }

    private fun registeredOrUnmapped(tool: String) =
        tool.takeIf { tools.capabilityOf(it) != null } ?: McpMetricsPort.UNMAPPED_TOOL

    internal fun recordToolCall(tool: String, decision: McpCallAuditor.Decision, client: String, startedAt: Long) {
        val result = when (decision) {
            McpCallAuditor.Decision.ALLOW -> AuditResult.SUCCESS
            McpCallAuditor.Decision.UNAVAILABLE -> AuditResult.FAILURE
            McpCallAuditor.Decision.DENY -> AuditResult.DENIED
        }
        metrics.toolCallCompleted(
            tool.takeIf { tools.capabilityOf(it) != null } ?: McpMetricsPort.UNMAPPED_TOOL,
            decision,
            result,
            Duration.ofNanos(System.nanoTime() - startedAt),
            McpMetricsPort.ChannelTags(McpMetricsPort.McpChannel.CUSTOMER, client, taint.tainted),
        )
    }
}
