// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.libs.domain.event.DomainEvent
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0400 D5 — the customer ended one account's MCP scope earlier. Published on the
 * payment-proposal topic (keyed by grant id) beside the mandate events, so no existing delegation
 * projection sees a type it does not know. Identifiers and instants only.
 */
data class McpGrantValidityShortened(
    override val aggregateId: UUID,
    val partyId: UUID,
    val mcpClientId: String,
    val previousValidTo: OffsetDateTime?,
    val validTo: OffsetDateTime,
    override val occurredAt: Instant,
) : DomainEvent(occurredAt) {
    override val aggregateType = "DelegationGrant"
    override val eventType = EVENT_TYPE
    override val version = 1L

    companion object {
        const val EVENT_TYPE = "McpGrantValidityShortened"
    }
}
