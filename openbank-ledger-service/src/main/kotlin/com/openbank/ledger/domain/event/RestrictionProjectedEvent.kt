// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.domain.event

import com.openbank.libs.domain.event.DomainEvent
import java.time.Instant
import java.util.UUID

/**
 * Acknowledges that the ledger fence now enforces [restrictionRevision] of one restriction.
 * Additive event type on the single ledger topic. Carries ids and revisions ONLY: the ledger topic
 * is read broadly, so source, reason and amounts (possibly tipping-off WITHHELD) never ride it.
 * [aggregateId] is the restriction id; [version] is the account's restriction revision.
 */
data class RestrictionProjectedEvent(
    override val aggregateId: UUID,
    override val version: Long,
    override val occurredAt: Instant,
    val accountId: UUID,
    val restrictionRevision: Long,
    val disposition: String,
) : DomainEvent(occurredAt) {
    override val aggregateType = "Restriction"
    override val eventType = "RestrictionProjected"
}
