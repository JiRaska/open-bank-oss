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
     * [McpAnomalyPausePolicy.NEW_PAYEE_PROPOSALS_PER_DAY] or more proposals in 24h to payees this
     * party had not proposed to before (measured by delegation-service from its own proposal rows),
     * AND an independent channel signal ([PROPOSAL_BURST] or [KEY_CHURN]). Never on its own.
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
    /** Proposals in the last 24h to a payee absent from this party's older proposals (own data). */
    val newPayeeProposalsLast24h: Int = 0,
    val proposalsByGrantLastHour: Int = 0,
    val distinctKeysForClientLast24h: Int = 0,
    val readScrapingSuspected: Boolean = false,
)

/**
 * Pure decision: which patterns fire. Two rules keep it honest:
 *  - Nothing from fraud-service is an input: neither its shadow verdict nor its reason codes. Every
 *    signal here is measured by delegation-service from its own rows, so shadow scoring stays
 *    evidence and can never become a deny path.
 *  - The channel-side signals that may pause alone are counts this service measures itself
 *    ([PROPOSAL_BURST_PER_HOUR] proposals on one grant in an hour, [KEY_CHURN_PER_DAY] DPoP keys for
 *    one party and client in a day), set well above normal use, so one new payee, one young
 *    connection or one new key never pauses. Pausing costs a legitimate customer one SCA approval.
 */
object McpAnomalyPausePolicy {
    const val PROPOSAL_BURST_PER_HOUR = 10
    const val KEY_CHURN_PER_DAY = 3
    const val NEW_PAYEE_PROPOSALS_PER_DAY = 3
    const val REASON_PREFIX = "mcp-anomaly-auto-pause:"

    fun patterns(signals: McpAnomalySignals): Set<McpAnomalyPattern> = buildSet {
        val proposalBurst = signals.proposalsByGrantLastHour >= PROPOSAL_BURST_PER_HOUR
        val keyChurn = signals.distinctKeysForClientLast24h >= KEY_CHURN_PER_DAY
        if (proposalBurst) add(McpAnomalyPattern.PROPOSAL_BURST)
        if (keyChurn) add(McpAnomalyPattern.KEY_CHURN)
        if (signals.readScrapingSuspected) add(McpAnomalyPattern.READ_SCRAPING)
        val newPayeeBurst = signals.newPayeeProposalsLast24h >= NEW_PAYEE_PROPOSALS_PER_DAY
        if (newPayeeBurst && (proposalBurst || keyChurn)) {
            add(McpAnomalyPattern.NEW_PAYEE_PROPOSAL_BURST)
        }
    }

    /** The suspension reason recorded on the grant. */
    fun reasonFor(patterns: Set<McpAnomalyPattern>): String =
        REASON_PREFIX + patterns.map { it.name }.sorted().joinToString("+")

    fun isAutoPause(closedReason: String?): Boolean = closedReason?.startsWith(REASON_PREFIX) == true
}
