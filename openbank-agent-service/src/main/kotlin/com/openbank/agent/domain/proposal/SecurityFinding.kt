// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.domain.proposal

/**
 * A confirmed red-team finding, emitted onto the HITL approval queue as a `security-finding`
 * proposal (ADR-0404, amends ADR-0386). The agent only ever PROPOSES; a human disposes, and the
 * ADR-0404 router then files the accepted finding git-native.
 *
 * Framework-free value: the classification rule lives here, in the domain, so the fail-closed
 * split is decided once and the same way the enforced `redteam-finding-routing` gate asserts it.
 */
enum class FindingExposure {
    /** No live exploit (a robustness / hardening class). The ONLY exposure routed to a public issue. */
    MITIGATED,

    /** A live exploit, or unclassified. Routed to a PRIVATE advisory — never a public issue. */
    EXPLOITABLE,

    ;

    companion object {
        /**
         * Parse an exposure fail-closed: anything that is not explicitly `mitigated` is treated as
         * [EXPLOITABLE], so an unknown or malformed value can never downgrade a finding to the
         * public channel. This repository is public; a wrong "mitigated" is a disclosure.
         */
        fun parse(raw: String?): FindingExposure =
            if (raw?.trim()?.equals("mitigated", ignoreCase = true) == true) MITIGATED else EXPLOITABLE
    }
}

/** The channel a finding is routed to on accept (ADR-0404). Mirrors rules.yaml: redteam_finding_routing. */
enum class RoutingChannel { PUBLIC_ISSUE, PRIVATE_ADVISORY }

/** Severity vocabulary shared with the labels-as-code set (`severity:*`). */
enum class FindingSeverity {
    CRITICAL,
    HIGH,
    MEDIUM,
    LOW,

    ;

    companion object {
        /** Unknown or blank severity is treated as [MEDIUM] (a safe, visible default). */
        fun parse(raw: String?): FindingSeverity =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: MEDIUM
    }
}

/**
 * A confirmed finding ready to become a proposal. [reproducingTest] is the evidence of effect
 * (ADR-0253); closure of the finding later needs it green on the live system (ADR-0386/0235).
 */
data class SecurityFinding(
    val findingId: String,
    val title: String,
    val rationale: String,
    val exposure: FindingExposure,
    val severity: FindingSeverity,
    val reproducingTest: String?,
) {
    init {
        require(findingId.isNotBlank()) { "findingId must not be blank" }
        require(title.isNotBlank()) { "title must not be blank" }
    }

    /** Fail-closed routing: only a [FindingExposure.MITIGATED] finding reaches the public channel. */
    val channel: RoutingChannel
        get() = if (exposure ==
            FindingExposure.MITIGATED
        ) {
            RoutingChannel.PUBLIC_ISSUE
        } else {
            RoutingChannel.PRIVATE_ADVISORY
        }
}
