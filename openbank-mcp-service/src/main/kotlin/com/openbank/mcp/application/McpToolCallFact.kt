// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.application

import java.time.Instant
import java.util.UUID

/**
 * One customer-channel `tools/call` as a bounded telemetry fact (ADR-0384 D2,
 * `mcp.customer.tool-call.v1` on `openbank.mcp.customer.tool-calls`).
 *
 * **Telemetry, not audit.** The hash-linked ADR-0226 audit event stays the per-action record; this
 * fact feeds the warehouse (ADR-0384 D3) and abuse signals, and is written to a plain outbox that
 * never takes the audit chain lock.
 *
 * **Closed by construction.** Every field is a bank-defined value: an enum, a number, a registered
 * tool/capability name, the allowlisted client id, or the party id from the VERIFIED token. The type
 * has no field that could hold argument values, response bodies, IBANs, amounts or free text, and
 * [of] never sees them — the response contributes its byte COUNT only.
 *
 * **Party id is raw on purpose** (ADR-0384 D2/D3): it travels only on the authenticated in-cluster
 * hop, and analytics-sink is the single key holder that replaces it with a per-party keyed reference
 * derived under a Vault Transit key — the key that party erasure destroys. A source-side pseudonym
 * under one static key could not be crypto-shredded per party.
 */
data class McpToolCallFact(
    val eventId: UUID,
    val occurredAt: Instant,
    val clientId: String,
    val partyId: UUID?,
    val tool: String,
    val capability: String?,
    val outcome: Outcome,
    val reason: Reason?,
    val latencyMs: Long,
    val responseBytes: Int,
    val synthetic: Boolean,
) {
    val schemaVersion: Int get() = SCHEMA_VERSION
    val channel: String get() = CHANNEL

    /** How the call ended. Closed set. */
    enum class Outcome { SUCCESS, DENIED, UNAVAILABLE, DOWNSTREAM_REJECTED }

    /** Why a non-success call ended so. Closed set; never the free-text audit reason. */
    enum class Reason { NO_PARTY, GRANT_LOOKUP_UNAVAILABLE, REFUSED, REFUSED_UNAVAILABLE, DOWNSTREAM_REJECTED }

    companion object {
        const val SCHEMA_VERSION = 1
        const val CHANNEL = "customer"
        const val EVENT_TYPE = "mcp.customer.tool-call.v1"
        const val TOPIC = "openbank.mcp.customer.tool-calls"

        /** The JSON keys the fact may carry — asserted by the leak test and the AsyncAPI schema. */
        val FIELDS = setOf(
            "schemaVersion", "eventId", "occurredAt", "channel", "clientId", "partyId", "tool",
            "capability", "outcome", "reason", "latencyMs", "responseBytes", "synthetic",
        )
    }
}
