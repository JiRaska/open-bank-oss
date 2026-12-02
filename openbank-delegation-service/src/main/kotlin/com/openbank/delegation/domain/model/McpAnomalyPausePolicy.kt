// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

/**
 * The high-confidence abuse patterns that may pause an MCP_CLIENT grant (ADR-0384 D4/D5 follow-up).
 * Closed set: the metric label and the suspension reason code are these names.
 */
enum class McpAnomalyPattern {
    /** fraud-service saw a burst of proposals to never-paid payees (its NEW_PAYEE_BURST reason). */
    NEW_PAYEE_PROPOSAL_BURST,

    /** fraud-service's shadow verdict was DECLINE: several independent signals at once. */
    FRAUD_SHADOW_DECLINE,

    /** One grant created [McpAnomalyPausePolicy.PROPOSAL_BURST_PER_HOUR] or more proposals in an hour. */
    PROPOSAL_BURST,

    /** [McpAnomalyPausePolicy.KEY_CHURN_PER_DAY] or more distinct DPoP keys for one (party, client) in 24h. */
    KEY_CHURN,

    /**
     * Read-scraping volume from mcp-service per-call events. Reserved: no producer exists on main
     * yet (#16605 stream E), so nothing can emit it today; the input is typed so wiring it is additive.
     */
    READ_SCRAPING,
}

/** Signals the policy reads. Every count is already bounded and party-scoped by the caller. */
data class McpAnomalySignals(
    val fraudReasons: List<String> = emptyList(),
    val fraudVerdict: String? = null,
    val proposalsByGrantLastHour: Int = 0,
    val distinctKeysForClientLast24h: Int = 0,
    val readScrapingSuspected: Boolean = false,
)

/**
 * Pure decision: which patterns fire. Deliberately only HIGH-confidence patterns — pausing costs a
 * legitimate customer one SCA tap to resume, so a single weak signal (one new payee, one young
 * connection) never pauses.
 */
object McpAnomalyPausePolicy {
    const val PROPOSAL_BURST_PER_HOUR = 10
    const val KEY_CHURN_PER_DAY = 3
    const val REASON_PREFIX = "mcp-anomaly-auto-pause:"

    fun patterns(signals: McpAnomalySignals): Set<McpAnomalyPattern> = buildSet {
        if ("NEW_PAYEE_BURST" in signals.fraudReasons) add(McpAnomalyPattern.NEW_PAYEE_PROPOSAL_BURST)
        if (signals.fraudVerdict == "DECLINE") add(McpAnomalyPattern.FRAUD_SHADOW_DECLINE)
        if (signals.proposalsByGrantLastHour >= PROPOSAL_BURST_PER_HOUR) add(McpAnomalyPattern.PROPOSAL_BURST)
        if (signals.distinctKeysForClientLast24h >= KEY_CHURN_PER_DAY) add(McpAnomalyPattern.KEY_CHURN)
        if (signals.readScrapingSuspected) add(McpAnomalyPattern.READ_SCRAPING)
    }

    /** The suspension reason recorded on the grant and carried by `DelegationSuspended`. */
    fun reasonFor(patterns: Set<McpAnomalyPattern>): String =
        REASON_PREFIX + patterns.map { it.name }.sorted().joinToString("+")

    fun isAutoPause(closedReason: String?): Boolean = closedReason?.startsWith(REASON_PREFIX) == true
}
