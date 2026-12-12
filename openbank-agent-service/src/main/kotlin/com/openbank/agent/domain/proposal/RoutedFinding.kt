// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.domain.proposal

/**
 * An accepted finding being handed to the ADR-0404 router. Carries ONLY what the router workflow's
 * `client_payload` needs and nothing attacker-free-text: an opaque [proposalId] plus the two routing
 * enums ([exposure], [severity]). The finding title and reproducing test are deliberately NOT here —
 * on a public repo a workflow_dispatch input is shown on the run page and run logs are world-readable,
 * so sensitive detail must never travel on the wire; it stays in the private agent HITL inbox and is
 * pulled from there by proposal id. [findingId] is kept for server-side logging only, never dispatched.
 * The fail-closed channel is implied by [exposure] and re-decided router-side.
 */
data class RoutedFinding(
    val findingId: String,
    val exposure: FindingExposure,
    val severity: FindingSeverity,
    val proposalId: String,
)

/** Outcome of attempting the git-native hand-off of an accepted finding (ADR-0404). */
enum class RouteOutcome {
    /** Dispatched to the router. */
    ROUTED,

    /** Routing is not configured (no GitHub token/repo) — fail-closed, nothing was sent. */
    NOT_CONFIGURED,

    /** The finding was already dispatched successfully; a repeat call never dispatches again. */
    ALREADY_ROUTED,

    /** The proposal exists but has not been accepted by a human yet. */
    NOT_APPROVED,

    /** The proposal is not a `security-finding` (ADR-0404) and cannot be routed this way. */
    NOT_A_FINDING,

    /** No such proposal. */
    NOT_FOUND,
}
