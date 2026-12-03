// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

/**
 * The high-confidence abuse patterns that may pause an MCP_CLIENT grant (ADR-0384 D4/D5 follow-up).
 * Closed set: the metric label and the suspension reason code are these names.
 */
enum class McpAnomalyPattern {
    /**
     * fraud-service reported a burst of proposals to never-paid payees (NEW_PAYEE_BURST) AND the
     * channel itself shows an independent signal ([PROPOSAL_BURST] or [KEY_CHURN]). The fraud
     * reason is an uncalibrated shadow measurement, so it never pauses on its own.
     */
    NEW_PAYEE_PROPOSAL_BURST,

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
    /** fraud-service shadow reason codes. Evidence only: read solely in combination (see policy). */
    val fraudReasons: List<String> = emptyList(),
    val proposalsByGrantLastHour: Int = 0,
    val distinctKeysForClientLast24h: Int = 0,
    val readScrapingSuspected: Boolean = false,
)

/**
 * Pure decision: which patterns fire. Two rules keep it honest:
 *  - A fraud-service SHADOW verdict is never a pause signal (shadow is evidence, not a deny path),
 *    and a shadow reason code never pauses alone: NEW_PAYEE_BURST counts only together with an
 *    independent channel-side signal.
 *  - The channel-side signals that may pause alone are counts this service measures itself
 *    ([PROPOSAL_BURST_PER_HOUR] proposals on one grant in an hour, [KEY_CHURN_PER_DAY] DPoP keys for
 *    one party and client in a day), set well above normal use, so one new payee, one young
 *    connection or one new key never pauses. Pausing costs a legitimate customer one SCA approval.
 */
object McpAnomalyPausePolicy {
    const val PROPOSAL_BURST_PER_HOUR = 10
    const val KEY_CHURN_PER_DAY = 3
    const val REASON_PREFIX = "mcp-anomaly-auto-pause:"

    fun patterns(signals: McpAnomalySignals): Set<McpAnomalyPattern> = buildSet {
        val proposalBurst = signals.proposalsByGrantLastHour >= PROPOSAL_BURST_PER_HOUR
        val keyChurn = signals.distinctKeysForClientLast24h >= KEY_CHURN_PER_DAY
        if (proposalBurst) add(McpAnomalyPattern.PROPOSAL_BURST)
        if (keyChurn) add(McpAnomalyPattern.KEY_CHURN)
        if (signals.readScrapingSuspected) add(McpAnomalyPattern.READ_SCRAPING)
        if ("NEW_PAYEE_BURST" in signals.fraudReasons && (proposalBurst || keyChurn)) {
            add(McpAnomalyPattern.NEW_PAYEE_PROPOSAL_BURST)
        }
    }

    /** The suspension reason recorded on the grant. */
    fun reasonFor(patterns: Set<McpAnomalyPattern>): String =
        REASON_PREFIX + patterns.map { it.name }.sorted().joinToString("+")

    fun isAutoPause(closedReason: String?): Boolean = closedReason?.startsWith(REASON_PREFIX) == true
}
