// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.MandatePayeePolicy
import com.openbank.libs.domain.event.DomainEvent
import java.time.Instant
import java.util.UUID

/**
 * ADR-0400 D8 — a customer created, changed or removed the spending mandate of one MCP grant.
 * Published on the payment-proposal topic (keyed by grant id) so no existing delegation consumer
 * sees it. Data-minimised: no amounts, no listed IBANs — the policy KIND and whether the change
 * widened (and therefore consumed SCA) are what audit and abuse signals need.
 */
/** ADR-0400 D8 — closed vocabulary of mandate-change causes. */
enum class McpMandateChangeReason { CUSTOMER_EDIT, GRANT_EXPIRY_CLAMP, CONNECT_DEFAULT }

data class McpSpendingMandateChanged(
    /** The grant id: one mandate stream per grant, so a removal and a re-creation stay ordered. */
    override val aggregateId: UUID,
    /** Null when the mandate was removed. */
    val mandateId: UUID?,
    val partyId: UUID,
    val mcpClientId: String,
    val revision: Long,
    /** Null when the mandate was removed. */
    val payeePolicy: MandatePayeePolicy?,
    val removed: Boolean,
    val widened: Boolean,
    val scaConsumed: Boolean,
    /**
     * Why the mandate changed: the customer's own edit, the V54 database trigger clamping its
     * expiry to a shortened grant, or the default created at connect activation. The last two
     * write this same payload from SQL.
     */
    val reason: McpMandateChangeReason = McpMandateChangeReason.CUSTOMER_EDIT,
    override val occurredAt: Instant,
) : DomainEvent(occurredAt) {
    override val aggregateType = "McpSpendingMandate"

    val grantId: UUID get() = aggregateId
    override val eventType = EVENT_TYPE
    override val version = 1L

    companion object {
        const val EVENT_TYPE = "McpSpendingMandateChanged"
    }
}
